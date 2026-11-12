/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.parameters.Parameters;
import io.helidon.common.uri.UriQuery;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.SetCookie;
import io.helidon.http.Status;
import io.helidon.json.JsonArray;
import io.helidon.json.JsonObject;
import io.helidon.json.JsonString;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.EndpointConfig;
import io.helidon.security.ProviderRequest;
import io.helidon.security.Role;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse;
import io.helidon.security.SecurityTime;
import io.helidon.security.Subject;
import io.helidon.security.jwt.Jwt;
import io.helidon.security.jwt.SignedJwt;
import io.helidon.security.jwt.jwk.Jwk;
import io.helidon.security.jwt.jwk.JwkKeys;
import io.helidon.security.jwt.jwk.JwkOctet;
import io.helidon.security.providers.oidc.common.OidcConfig;
import io.helidon.security.providers.oidc.common.RedirectAttemptCounterStrategy;
import io.helidon.security.providers.oidc.common.Tenant;
import io.helidon.security.providers.oidc.common.TenantConfig;
import io.helidon.webclient.api.HttpClientRequest;
import io.helidon.webclient.api.HttpClientResponse;
import io.helidon.webclient.api.WebClient;

import org.junit.jupiter.api.Test;

import static io.helidon.security.providers.oidc.common.RedirectAttemptCounterStrategy.COOKIE;
import static io.helidon.security.providers.oidc.common.RedirectAttemptCounterStrategy.NONE;
import static io.helidon.security.providers.oidc.common.RedirectAttemptCounterStrategy.PARAM;
import static io.helidon.security.providers.oidc.common.spi.TenantConfigFinder.DEFAULT_TENANT_ID;
import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.hasItems;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit test for {@link TenantAuthenticationHandler}.
 */
class TenantAuthenticationHandlerTest {
    private static final String ATTEMPT_PARAM = "h_ra";
    private static final JwkKeys TEST_KEYS = JwkKeys.builder()
            .addKey(Jwk.NONE_JWK)
            .build();
    private static final Instant JWT_TIME = Instant.parse("2020-01-01T12:00:00Z");
    private static final SecurityTime JWT_CLOCK = SecurityTime.builder()
            .timeZone(ZoneOffset.UTC)
            .value(ChronoField.INSTANT_SECONDS, JWT_TIME.getEpochSecond())
            .value(ChronoField.NANO_OF_SECOND, 0)
            .build();

    @Test
    public void testCustomJwtGroupsPath() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .build();

        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(oidcConfig);

        TenantAuthenticationHandler authenticationHandler = new TenantAuthenticationHandler(oidcConfig,
                                                                                            tenant,
                                                                                            true,
                                                                                            "realm_access/roles",
                                                                                            null,
                                                                                            true);
        Instant now = Instant.now();
        Jwt jwt = Jwt.builder()
                .subject("user1-id")
                .preferredUsername("user1")
                .algorithm("none")
                .issueTime(now)
                .expirationTime(now.plus(1, ChronoUnit.HOURS))
                .addPayloadClaim("realm_access",
                                 JsonObject.create(Map.of("roles",
                                                          JsonArray.createStrings(List.of("inventory:read",
                                                                                          "inventory:write")))))
                .build();
        SignedJwt signedJwt = SignedJwt.sign(jwt, Jwk.NONE_JWK);

        Subject subject = authenticationHandler.buildSubject(jwt, signedJwt, null);

        assertThat(subject.grants(Role.class), hasItems(Role.create("inventory:read"), Role.create("inventory:write")));
    }

    @Test
    public void testConfiguredCustomJwtGroupsPathWithSeparator() {
        OidcProvider provider = OidcProvider.create(Config.create().get("security.oidc-custom-groups"));
        Instant now = Instant.now();
        Jwt jwt = Jwt.builder()
                .subject("user1-id")
                .preferredUsername("user1")
                .algorithm("none")
                .issueTime(now)
                .expirationTime(now.plus(1, ChronoUnit.HOURS))
                .addPayloadClaim("realm_access",
                                 JsonObject.create(Map.of("roles",
                                                          JsonString.create("inventory:read,inventory:write"))))
                .build();
        SignedJwt signedJwt = SignedJwt.sign(jwt, Jwk.NONE_JWK);

        AuthenticationResponse authenticationResponse = provider.authenticate(bearerRequest(signedJwt.tokenContent()));

        assertThat(authenticationResponse.description().orElse("Unexpected authentication response"),
                   authenticationResponse.status(),
                   is(SecurityResponse.SecurityStatus.SUCCESS));
        Subject subject = authenticationResponse.user().orElseThrow();
        assertThat(subject.grants(Role.class), hasItems(Role.create("inventory:read"), Role.create("inventory:write")));
    }

    @Test
    public void testPlainAccessTokenCookieWithEncryptedDefaultFailsAuthentication() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .signJwk(TEST_KEYS)
                .frontendUriAllowList(frontendAllowList("http://localhost:1234"))
                .useCookie(true)
                .useHeader(false)
                .redirect(false)
                .build();
        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(oidcConfig);
        TenantAuthenticationHandler authenticationHandler = new TenantAuthenticationHandler(oidcConfig, tenant, false, false);
        String tokenJson = "{\"accessToken\":\"dummy\",\"remotePeer\":\"127.0.0.1\"}";
        String oldPlainCookie = OidcConfig.DEFAULT_COOKIE_NAME + "="
                + Base64.getEncoder().encodeToString(tokenJson.getBytes(StandardCharsets.UTF_8));

        AuthenticationResponse response = authenticationHandler.authenticate(DEFAULT_TENANT_ID,
                                                                             requestWithCookies(oldPlainCookie));

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(response.statusCode().orElseThrow(), is(401));
        assertThat(response.description().orElseThrow(), is("Invalid access token"));
    }

    @Test
    public void testMalformedCompressedIdTokenCookieFailsAuthentication() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .signJwk(TEST_KEYS)
                .frontendUriAllowList(frontendAllowList("http://localhost:1234"))
                .useCookie(true)
                .useHeader(false)
                .redirect(false)
                .cookieEncryptionEnabledIdToken(false)
                .cookieCompressionEnabledIdToken(true)
                .build();
        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(oidcConfig);
        TenantAuthenticationHandler authenticationHandler = new TenantAuthenticationHandler(oidcConfig, tenant, false, false);
        String malformedCookie = oidcConfig.idTokenCookieHandler().cookieName() + "=~not-base64";

        AuthenticationResponse response = authenticationHandler.authenticate(DEFAULT_TENANT_ID,
                                                                             requestWithCookies(malformedCookie));

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(response.statusCode().orElseThrow(), is(401));
        assertThat(response.description().orElseThrow(), is("Invalid id token"));
    }

    @Test
    public void testOriginalUri() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .build();

        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(oidcConfig);

        TenantAuthenticationHandler authenticationHandler = new TenantAuthenticationHandler(oidcConfig,
                                                                                           tenant,
                                                                                           false,
                                                                                           true);
        ProviderRequest providerRequest = mock(ProviderRequest.class);
        SecurityEnvironment securityEnvironment = SecurityEnvironment.builder()
                .header(Security.HEADER_ORIG_URI, "/test?someUri=value")
                .targetUri(URI.create("http://localhost:1234/incorrect"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/test?someUri=value"));

        securityEnvironment = SecurityEnvironment.builder()
                .header(Security.HEADER_ORIG_URI, "/noQuery")
                .targetUri(URI.create("http://localhost:1234/incorrect"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/noQuery"));
    }

    @Test
    public void testOriginalUriMissingHeader() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .build();

        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(oidcConfig);

        TenantAuthenticationHandler authenticationHandler = new TenantAuthenticationHandler(oidcConfig,
                                                                                           tenant,
                                                                                           false,
                                                                                           true);
        ProviderRequest providerRequest = mock(ProviderRequest.class);
        SecurityEnvironment securityEnvironment = SecurityEnvironment.builder()
                .targetUri(URI.create("http://localhost:1234/test?someUri=value"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/test?someUri=value"));

        securityEnvironment = SecurityEnvironment.builder()
                .targetUri(URI.create("http://localhost:1234/noQuery"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/noQuery"));

        securityEnvironment = SecurityEnvironment.builder()
                .targetUri(URI.create("http://localhost:1234/raw%2Fpath?return=https%3A%2F%2Fexample.com%2Ftest"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest),
                   is("/raw%2Fpath?return=https%3A%2F%2Fexample.com%2Ftest"));

        securityEnvironment = SecurityEnvironment.builder()
                .targetUri(URI.create("http://localhost:1234/noQuery?"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/noQuery?"));
    }

    @Test
    public void testOriginalUriIgnoresNonLocalHeader() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .build();

        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(oidcConfig);

        TenantAuthenticationHandler authenticationHandler = new TenantAuthenticationHandler(oidcConfig,
                                                                                           tenant,
                                                                                           false,
                                                                                           true);
        ProviderRequest providerRequest = mock(ProviderRequest.class);
        SecurityEnvironment securityEnvironment = SecurityEnvironment.builder()
                .header(Security.HEADER_ORIG_URI, "https://example.com/test")
                .targetUri(URI.create("http://localhost:1234/test?someUri=value"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/test?someUri=value"));

        securityEnvironment = SecurityEnvironment.builder()
                .header(Security.HEADER_ORIG_URI, "//example.com/test")
                .targetUri(URI.create("http://localhost:1234/noQuery"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/noQuery"));

        securityEnvironment = SecurityEnvironment.builder()
                .header(Security.HEADER_ORIG_URI, "/\\example.com/test")
                .targetUri(URI.create("http://localhost:1234/backslash"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/backslash"));

        securityEnvironment = SecurityEnvironment.builder()
                .header(Security.HEADER_ORIG_URI, "/%2f%2fexample.com/test")
                .targetUri(URI.create("http://localhost:1234/encodedSlash"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);

        assertThat(authenticationHandler.origUri(providerRequest), is("/encodedSlash"));
    }

    @Test
    public void testLocalRedirectUriValidation() {
        assertThat(OidcUtil.localRedirectUri("/test").orElseThrow(), is("/test"));
        assertThat(OidcUtil.localRedirectUri("/raw%2Fpath?return=https%3A%2F%2Fexample.com%2Ftest").orElseThrow(),
                   is("/raw%2Fpath?return=https%3A%2F%2Fexample.com%2Ftest"));
        assertThat(OidcUtil.localRedirectUri("https://example.com/test").isEmpty(), is(true));
        assertThat(OidcUtil.localRedirectUri("//example.com/test").isEmpty(), is(true));
        assertThat(OidcUtil.localRedirectUri("/\\example.com/test").isEmpty(), is(true));
        assertThat(OidcUtil.localRedirectUri("/%2f%2fexample.com/test").isEmpty(), is(true));
        assertThat(OidcUtil.localRedirectUri("/%5cexample.com/test").isEmpty(), is(true));
        assertThat(OidcUtil.localRedirectUri("/test\nset-cookie: test=value").isEmpty(), is(true));
    }

    @Test
    public void testRedirectAttemptParamStrategy() {
        OidcConfig oidcConfig = oidcConfig(PARAM);
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);

        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(),
                                                         DEFAULT_TENANT_ID,
                                                         "/test?someUri=value"),
                   is(1));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(), DEFAULT_TENANT_ID, "/test?someUri=value&"
                + ATTEMPT_PARAM + "=4"), is(4));
    }

    @Test
    public void testRedirectAttemptCookieStrategy() {
        OidcConfig oidcConfig = oidcConfig(COOKIE);
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);
        String state = "/test?someUri=value";
        String otherState = "/other?someUri=value";

        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(), DEFAULT_TENANT_ID, state), is(0));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         state,
                                                                                         4)),
                                                        DEFAULT_TENANT_ID,
                                                        state),
                   is(4));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         otherState,
                                                                                         4)),
                                                        DEFAULT_TENANT_ID,
                                                        state),
                   is(0));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         "tenant-a",
                                                                                         state,
                                                                                         4)),
                                                        DEFAULT_TENANT_ID,
                                                        state),
                   is(0));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         state,
                                                                                         4)),
                                                        DEFAULT_TENANT_ID,
                                                        state + "&accessToken=token&id_token=id-token&h_tenant=tenant"),
                   is(0));
    }

    @Test
    public void testRedirectAttemptCookieStrategyWithQueryParamTokenPropagation() {
        OidcConfig oidcConfig = oidcConfig(COOKIE, true);
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);
        String state = "/test?someUri=value";
        String stateWithTokens = state + "&accessToken=token&id_token=id-token&h_tenant=tenant";
        String stateWithMoreTokens = stateWithTokens + "&accessToken=next-token&id_token=next-id-token";
        String stateWithManyParams = "/test?k548985=1&k764588=1&k641847=1&k970313=1&k64254=1&k814904=1"
                + "&k504434=1&k906606=1&k239978=1&k301748=1&k136569=1&k998473=1";
        String stateWithManyParamsAndTokens = stateWithManyParams
                + "&accessToken=token&id_token=id-token&h_tenant=tenant";

        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         state,
                                                                                         4)),
                                                        DEFAULT_TENANT_ID,
                                                        stateWithTokens),
                   is(4));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         stateWithManyParams,
                                                                                         4)),
                                                        DEFAULT_TENANT_ID,
                                                        stateWithManyParamsAndTokens),
                   is(4));
        assertThat(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, stateWithMoreTokens),
                   is(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, state)));
        assertThat(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, stateWithManyParamsAndTokens),
                   is(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, stateWithManyParams)));
        assertThat(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, state + "&other=value")
                           .equals(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, state)),
                   is(false));
        assertThat(RedirectAttemptCookie.name(oidcConfig, "tenant-a", state)
                           .equals(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, state)),
                   is(false));
    }

    @Test
    public void testRedirectAttemptCookieStrategyWithInvalidCookieValue() {
        OidcConfig oidcConfig = oidcConfig(COOKIE);
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);
        String state = "/test?someUri=value";

        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         state,
                                                                                         "invalid")),
                                                        DEFAULT_TENANT_ID,
                                                        state),
                   is(oidcConfig.maxRedirects()));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         state,
                                                                                         "999999999999999999999")),
                                                        DEFAULT_TENANT_ID,
                                                        state),
                   is(oidcConfig.maxRedirects()));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         state,
                                                                                         "-1")),
                                                        DEFAULT_TENANT_ID,
                                                        state),
                   is(oidcConfig.maxRedirects()));
        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(attemptCookie(oidcConfig,
                                                                                         DEFAULT_TENANT_ID,
                                                                                         state,
                                                                                         "0")),
                                                        DEFAULT_TENANT_ID,
                                                        state),
                   is(oidcConfig.maxRedirects()));
    }

    @Test
    public void testRedirectAttemptCookieStrategyWithEncodedQueryParamNames() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .signJwk(TEST_KEYS)
                .frontendUriAllowList(frontendAllowList("http://localhost:1234"))
                .redirectAttemptCounterStrategy(COOKIE)
                .useParam(true)
                .paramName("access token")
                .idTokenParamName("id token")
                .paramTenantName("h tenant")
                .build();
        String state = "/test?someUri=value&h_ra=4";
        String stateWithTokens = state + "&access+token=token"
                + "&id+token=id-token"
                + "&h+tenant=tenant";
        String stateWithPercentEncodedName = state + "&%61ccess+token=token"
                + "&id+token=id-token"
                + "&h+tenant=tenant";

        assertThat(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, stateWithTokens),
                   is(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, state)));
        assertThat(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, stateWithPercentEncodedName),
                   is(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, state)));
        assertThat(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, "/test?someUri=value&h_ra=5")
                           .equals(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, state)),
                   is(false));
    }

    @Test
    public void testRedirectAttemptNoneStrategy() {
        OidcConfig oidcConfig = oidcConfig(NONE);
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);

        assertThat(authenticationHandler.redirectAttempt(requestWithCookies(ATTEMPT_PARAM + "=4"),
                                                         DEFAULT_TENANT_ID,
                                                         "/test?someUri=value&" + ATTEMPT_PARAM + "=4"),
                   is(0));
    }

    @Test
    public void testRedirectAttemptNoneStrategyIgnoresMaxRedirects() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .signJwk(TEST_KEYS)
                .frontendUriAllowList(frontendAllowList("http://localhost:1234"))
                .redirectAttemptCounterStrategy(NONE)
                .maxRedirects(0)
                .build();
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);

        AuthenticationResponse response = authenticationHandler.authenticate(DEFAULT_TENANT_ID, requestWithCookies());

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE_FINISH));
    }

    @Test
    public void testSuccessfulAuthenticationClearsCookieCounter() {
        OidcConfig oidcConfig = oidcConfig(COOKIE);
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);
        ProviderRequest providerRequest = requestWithUri(URI.create("http://localhost:1234/test"),
                                                         attemptCookie(oidcConfig, DEFAULT_TENANT_ID, "/test", 1));

        assertThat(authenticationHandler.successCookies(List.of("other=value"), providerRequest, DEFAULT_TENANT_ID),
                   hasItem(startsWith(RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, "/test") + "=;")));
    }

    @Test
    public void testSuccessfulAuthenticationDoesNotClearMissingCookieCounter() {
        OidcConfig oidcConfig = oidcConfig(COOKIE);
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);
        ProviderRequest providerRequest = requestWithUri(URI.create("http://localhost:1234/test"),
                                                         attemptCookie(oidcConfig, DEFAULT_TENANT_ID, "/other", 1));
        List<String> cookies = List.of("other=value");

        assertThat(authenticationHandler.successCookies(cookies, providerRequest, DEFAULT_TENANT_ID), is(cookies));
    }

    @Test
    public void testRedirectAppendsAuthorizationParametersToEndpoint() {
        OidcConfig oidcConfig = oidcConfig(NONE);
        String authorizationEndpoint = "http://localhost:1234/authorize";
        Map<String, String> expectedLocationPrefixes = Map.of(
                authorizationEndpoint, authorizationEndpoint + "?client_id=test&",
                authorizationEndpoint + "?", authorizationEndpoint + "?client_id=test&",
                authorizationEndpoint + "?domain=identity%2Fdomain",
                authorizationEndpoint + "?domain=identity%2Fdomain&client_id=test&",
                authorizationEndpoint + "?domain=identity-domain&",
                authorizationEndpoint + "?domain=identity-domain&client_id=test&");

        for (Map.Entry<String, String> expected : expectedLocationPrefixes.entrySet()) {
            TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig, expected.getKey());
            AuthenticationResponse response = authenticationHandler.authenticate(DEFAULT_TENANT_ID, requestWithCookies());
            String location = response.responseHeaders()
                    .get(HeaderNames.LOCATION.defaultCase())
                    .getFirst();

            assertThat("Authorization endpoint: " + expected.getKey(),
                       location,
                       startsWith(expected.getValue()));
        }
    }

    @Test
    void testRedirectUsesAllowedRequestedUriInsteadOfHost() {
        OidcConfig config = redirectConfig()
                .frontendUriAllowList(frontendAllowList("https://frontend.example")).build();
        ProviderRequest request = requestWithUris(URI.create("https://frontend.example/protected"), "attacker.example");

        AuthenticationResponse response = authenticationHandler(config).authenticate(DEFAULT_TENANT_ID, request);
        URI location = URI.create(response.responseHeaders().get(HeaderNames.LOCATION.defaultCase()).getFirst());

        assertThat(UriQuery.create(location).first("redirect_uri").orElseThrow(),
                   is("https://frontend.example/oidc/redirect"));
    }

    @Test
    void testRedirectRequiresConfiguredOrAllowedFrontend() {
        OidcConfig config = redirectConfig().build();
        ProviderRequest request = requestWithUris(URI.create("http://localhost:1234/protected"), "localhost:1234");

        AuthenticationResponse response = authenticationHandler(config).authenticate(DEFAULT_TENANT_ID, request);

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE_FINISH));
        assertThat(response.statusCode().orElseThrow(), is(Status.UNAUTHORIZED_401.code()));
        assertThat(response.responseHeaders().get(HeaderNames.WWW_AUTHENTICATE.defaultCase()),
                   is(List.of("Bearer realm=\"helidon\"")));
        assertThat(response.responseHeaders().keySet(), not(hasItem(HeaderNames.LOCATION.defaultCase())));
    }

    @Test
    void testRedirectRejectsDisallowedFrontendWithoutDiscoveryContext() {
        OidcConfig config = redirectConfig()
                .frontendUriAllowList(frontendAllowList("https://allowed.example")).build();
        ProviderRequest request = requestWithUris(URI.create("https://attacker.example/protected"), "attacker.example");

        AuthenticationResponse response = authenticationHandler(config).authenticate(DEFAULT_TENANT_ID, request);

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE_FINISH));
        assertThat(response.statusCode().orElseThrow(), is(Status.UNAUTHORIZED_401.code()));
        assertThat(response.responseHeaders().get(HeaderNames.WWW_AUTHENTICATE.defaultCase()),
                   is(List.of("Bearer realm=\"helidon\"")));
        assertThat(response.responseHeaders().keySet(), not(hasItem(HeaderNames.LOCATION.defaultCase())));
    }

    @Test
    void testRedirectRejectsInvalidRequestedUriOrigin() {
        OidcConfig config = redirectConfig().frontendUriAllowList(AllowList.builder().allowAll(true).build()).build();
        ProviderRequest request = requestWithUris(URI.create("ftp://frontend.example/protected"), "frontend.example");

        AuthenticationResponse response = authenticationHandler(config).authenticate(DEFAULT_TENANT_ID, request);

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE_FINISH));
        assertThat(response.statusCode().orElseThrow(), is(Status.UNAUTHORIZED_401.code()));
        assertThat(response.responseHeaders().get(HeaderNames.WWW_AUTHENTICATE.defaultCase()),
                   is(List.of("Bearer realm=\"helidon\"")));
        assertThat(response.responseHeaders().keySet(), not(hasItem(HeaderNames.LOCATION.defaultCase())));
    }

    @Test
    void testFrontendRejectionUsesTenantRealm() {
        OidcConfig config = redirectConfig()
                .frontendUriAllowList(frontendAllowList("https://allowed.example")).build();
        TenantConfig tenantConfig = TenantConfig.tenantBuilder()
                .name("tenant-a")
                .realm("tenant-realm")
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .build();
        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(tenantConfig);
        when(tenant.authorizationEndpointUri()).thenReturn("http://localhost:1234/authorize");
        TenantAuthenticationHandler handler = new TenantAuthenticationHandler(config, tenant, false, true);

        for (String origin : List.of("https://attacker.example", "ftp://frontend.example")) {
            ProviderRequest request = requestWithUris(URI.create(origin + "/protected"), "attacker.example");

            AuthenticationResponse response = handler.authenticate("tenant-a", request);

            assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE_FINISH));
            assertThat(response.statusCode().orElseThrow(), is(Status.UNAUTHORIZED_401.code()));
            assertThat(response.responseHeaders().get(HeaderNames.WWW_AUTHENTICATE.defaultCase()),
                       is(List.of("Bearer realm=\"tenant-realm\"")));
            assertThat(response.responseHeaders().keySet(), not(hasItem(HeaderNames.LOCATION.defaultCase())));
        }
    }

    @Test
    void testConfiguredFrontendUriDoesNotRequireAllowedOrigin() {
        OidcConfig config = redirectConfig().frontendUri("https://configured.example").build();
        ProviderRequest request = requestWithUris(URI.create("ftp://attacker.example/protected"), "attacker.example");

        AuthenticationResponse response = authenticationHandler(config).authenticate(DEFAULT_TENANT_ID, request);
        URI location = URI.create(response.responseHeaders().get(HeaderNames.LOCATION.defaultCase()).getFirst());

        assertThat(UriQuery.create(location).first("redirect_uri").orElseThrow(),
                   is("https://configured.example/oidc/redirect"));
    }

    @Test
    void testForceHttpsRedirectRequiresAllowedHttpsOrigin() {
        OidcConfig config = redirectConfig().forceHttpsRedirects(true)
                .frontendUriAllowList(frontendAllowList("http://frontend.example")).build();
        ProviderRequest request = requestWithUris(URI.create("http://frontend.example/protected"), "frontend.example");

        AuthenticationResponse response = authenticationHandler(config).authenticate(DEFAULT_TENANT_ID, request);

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE_FINISH));
        assertThat(response.statusCode().orElseThrow(), is(Status.UNAUTHORIZED_401.code()));
        assertThat(response.responseHeaders().keySet(), not(hasItem(HeaderNames.LOCATION.defaultCase())));
    }

    @Test
    void testForceHttpsRedirectNormalizesDefaultPort() {
        OidcConfig config = redirectConfig().forceHttpsRedirects(true)
                .frontendUriAllowList(frontendAllowList("https://frontend.example")).build();
        ProviderRequest request = requestWithUris(URI.create("http://frontend.example:80/protected"), "frontend.example:80");

        AuthenticationResponse response = authenticationHandler(config).authenticate(DEFAULT_TENANT_ID, request);
        URI location = URI.create(response.responseHeaders().get(HeaderNames.LOCATION.defaultCase()).getFirst());

        assertThat(UriQuery.create(location).first("redirect_uri").orElseThrow(),
                   is("https://frontend.example/oidc/redirect"));
    }

    @Test
    void testRedirectNormalizesExpandedIpv6() {
        OidcConfig config = redirectConfig()
                .frontendUriAllowList(frontendAllowList("https://[::1]")).build();
        ProviderRequest request = requestWithUris(URI.create("https://[0:0:0:0:0:0:0:1]/protected"), "attacker.example");

        AuthenticationResponse response = authenticationHandler(config).authenticate(DEFAULT_TENANT_ID, request);
        URI location = URI.create(response.responseHeaders().get(HeaderNames.LOCATION.defaultCase()).getFirst());

        assertThat(UriQuery.create(location).first("redirect_uri").orElseThrow(), is("https://[::1]/oidc/redirect"));
    }

    @Test
    public void testRedirectSetsCookieCounter() {
        OidcConfig oidcConfig = OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .signJwk(TEST_KEYS)
                .frontendUriAllowList(frontendAllowList("http://localhost:1234"))
                .redirectAttemptCounterStrategy(COOKIE)
                .cookieSecure(true)
                .cookieDomain("example.com")
                .cookiePath("/app")
                .cookieSameSite(SetCookie.SameSite.STRICT)
                .cookieHttpOnly(false)
                .build();
        TenantAuthenticationHandler authenticationHandler = authenticationHandler(oidcConfig);
        String state = "/app/test?resource=a";
        ProviderRequest providerRequest = requestWithUri(URI.create("http://localhost:1234" + state),
                                                         attemptCookie(oidcConfig, DEFAULT_TENANT_ID, state, 2));

        AuthenticationResponse response = authenticationHandler.authenticate(DEFAULT_TENANT_ID, providerRequest);
        List<String> cookies = response.responseHeaders().get(HeaderNames.SET_COOKIE.defaultCase());
        String cookieName = RedirectAttemptCookie.name(oidcConfig, DEFAULT_TENANT_ID, state);
        String cookieValue = cookies.stream()
                .filter(it -> it.startsWith(cookieName + "="))
                .findFirst()
                .orElseThrow();
        SetCookie cookie = SetCookie.parse(cookieValue);

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE_FINISH));
        assertThat(cookie.name(), is(cookieName));
        assertThat(cookie.value(), is("3"));
        assertThat(cookie.secure(), is(true));
        assertThat(cookie.httpOnly(), is(false));
        assertThat(cookie.domain().orElseThrow(), is("example.com"));
        assertThat(cookie.path().orElseThrow(), is("/app"));
        assertThat(cookie.sameSite().orElseThrow(), is(SetCookie.SameSite.STRICT));
    }

    @Test
    void testInboundJwtSkewUsesGlobalDefaultAndTenantOverride() {
        JwkKeys keys = signingKeys();
        String futureToken = futureToken(keys, "http://localhost:1234", "trusted");
        OidcConfig defaultConfig = oidcConfigForJwt(keys).build();
        OidcConfig globalConfig = oidcConfigForJwt(keys).jwtTimeSkew(Duration.ofMinutes(2)).build();
        TenantConfig inheritedTenant = tenantConfigForJwt("inherited").build();
        TenantConfig strictTenant = tenantConfigForJwt("strict").jwtTimeSkew(Duration.ofSeconds(5)).build();
        TenantConfig relaxedTenant = tenantConfigForJwt("relaxed").jwtTimeSkew(Duration.ofMinutes(2)).build();

        assertThat(authenticateToken(defaultConfig, defaultConfig, keys, futureToken).status(),
                   is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(authenticateToken(globalConfig, inheritedTenant, keys, futureToken).status(),
                   is(SecurityResponse.SecurityStatus.SUCCESS));
        assertThat(authenticateToken(globalConfig, strictTenant, keys, futureToken).status(),
                   is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(authenticateToken(defaultConfig, relaxedTenant, keys, futureToken).status(),
                   is(SecurityResponse.SecurityStatus.SUCCESS));
        assertThat(authenticateToken(defaultConfig, relaxedTenant, keys,
                                     futureToken(keys, "wrong-audience", "trusted")).status(),
                   is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(authenticateToken(defaultConfig, relaxedTenant, keys,
                                     futureToken(keys, "http://localhost:1234", "wrong-issuer")).status(),
                   is(SecurityResponse.SecurityStatus.FAILURE));
    }

    @Test
    void testConfiguredTenantInheritsFinalProviderJwtTimeSkew() {
        JwkKeys keys = signingKeys();
        Config source = Config.create(ConfigSources.create(Map.of(
                "client-id", "test",
                "client-secret", "secret",
                "identity-uri", "http://localhost:1234",
                "oidc-metadata-well-known", "false",
                "cookie-use", "false",
                "header-use", "true",
                "jwt-time-skew", "PT35S",
                "tenants.0.name", "inherited",
                "tenants.1.name", "overridden",
                "tenants.1.jwt-time-skew", "PT1M")));
        OidcConfig configured = OidcConfig.builder()
                .config(source)
                .frontendUri("http://localhost:1234")
                .redirect(false)
                .build();
        OidcConfig config = OidcConfig.builder()
                .config(source)
                .frontendUri("http://localhost:1234")
                .redirect(false)
                .jwtTimeSkew(Duration.ofMinutes(2))
                .build();
        Instant now = JWT_TIME;
        Jwt jwt = Jwt.builder()
                .subject("user")
                .preferredUsername("user")
                .issuer("trusted")
                .addAudience("http://localhost:1234")
                .algorithm(JwkOctet.ALG_HS256)
                .keyId("test-key")
                .issueTime(now.plusSeconds(90))
                .expirationTime(now.plusSeconds(3600))
                .build();
        String futureToken = SignedJwt.sign(jwt, keys).tokenContent();

        AuthenticationResponse configuredResponse = authenticateToken(configured,
                                                                      configured.tenantConfig("inherited"),
                                                                      keys,
                                                                      futureToken);
        assertThat(configuredResponse.status(), is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(configuredResponse.statusCode(), is(OptionalInt.of(401)));
        assertThat(configuredResponse.description(), is(Optional.of("Token not valid")));
        assertThat(configuredResponse.throwable(), is(Optional.empty()));

        AuthenticationResponse inheritedResponse = authenticateToken(config, config.tenantConfig("inherited"), keys, futureToken);
        assertThat(inheritedResponse.status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        assertThat(inheritedResponse.user().orElseThrow().principal().getName(), is("user"));

        AuthenticationResponse overriddenResponse = authenticateToken(config,
                                                                      config.tenantConfig("overridden"),
                                                                      keys,
                                                                      futureToken);
        assertThat(overriddenResponse.status(), is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(overriddenResponse.statusCode(), is(OptionalInt.of(401)));
        assertThat(overriddenResponse.description(), is(Optional.of("Token not valid")));
        assertThat(overriddenResponse.throwable(), is(Optional.empty()));
    }

    @Test
    void testAccessTokenValidationUsesCurrentSecurityClock() {
        JwkKeys keys = signingKeys();
        OidcConfig config = oidcConfigForJwt(keys).jwtTimeSkew(Duration.ofMinutes(1)).build();
        SecurityTime clock = mock(SecurityTime.class);
        when(clock.get()).thenReturn(JWT_TIME.atZone(ZoneOffset.UTC));
        Jwt jwt = Jwt.builder()
                .subject("user")
                .preferredUsername("user")
                .issuer("trusted")
                .addAudience("http://localhost:1234")
                .algorithm(JwkOctet.ALG_HS256)
                .keyId("test-key")
                .issueTime(JWT_TIME.plusSeconds(90))
                .expirationTime(JWT_TIME.plusSeconds(3600))
                .build();
        String token = SignedJwt.sign(jwt, keys).tokenContent();
        TenantAuthenticationHandler handler = new TenantAuthenticationHandler(config, jwtTenant(config, keys), false, false);

        assertThat(handler.authenticate(DEFAULT_TENANT_ID, jwtRequest(clock, token)).status(),
                   is(SecurityResponse.SecurityStatus.FAILURE));
        when(clock.get()).thenReturn(JWT_TIME.plusSeconds(31).atZone(ZoneOffset.UTC));
        assertThat(handler.authenticate(DEFAULT_TENANT_ID, jwtRequest(clock, token)).status(),
                   is(SecurityResponse.SecurityStatus.SUCCESS));
    }

    @Test
    void testCustomTenantCannotExceedInboundJwtTimeSkewLimit() {
        JwkKeys keys = signingKeys();
        TenantConfig tenantConfig = mock(TenantConfig.class);
        when(tenantConfig.jwtTimeSkew()).thenReturn(Optional.of(Duration.ofMinutes(6)));
        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(tenantConfig);

        assertThrows(IllegalArgumentException.class,
                     () -> new TenantAuthenticationHandler(oidcConfigForJwt(keys).build(), tenant, false, false));
    }

    @Test
    void testIdTokenClockSkewUsesProviderSetting() {
        JwkKeys keys = signingKeys();
        OidcConfig defaults = oidcConfigForJwt(keys).useCookie(true).build();
        OidcConfig relaxed = oidcConfigForJwt(keys).useCookie(true).jwtTimeSkew(Duration.ofMinutes(2)).build();
        Instant now = JWT_TIME;
        Jwt accessJwt = Jwt.builder()
                .subject("user")
                .preferredUsername("user")
                .issuer("trusted")
                .addAudience("http://localhost:1234")
                .algorithm(JwkOctet.ALG_HS256)
                .keyId("test-key")
                .issueTime(now)
                .expirationTime(now.plusSeconds(3600))
                .build();
        String accessToken = SignedJwt.sign(accessJwt, keys).tokenContent();
        String idToken = futureToken(keys, "test", "trusted");
        String defaultCookie = defaults.idTokenCookieHandler().createCookie(idToken).build().toString().split(";", 2)[0];
        String relaxedCookie = relaxed.idTokenCookieHandler().createCookie(idToken).build().toString().split(";", 2)[0];
        TenantAuthenticationHandler defaultHandler = new TenantAuthenticationHandler(defaults,
                                                                                      jwtTenant(defaults, keys),
                                                                                      false,
                                                                                      false);
        TenantAuthenticationHandler relaxedHandler = new TenantAuthenticationHandler(relaxed,
                                                                                      jwtTenant(relaxed, keys),
                                                                                      false,
                                                                                      false);

        assertThat(defaultHandler.authenticate(DEFAULT_TENANT_ID, jwtRequest(JWT_CLOCK, accessToken, defaultCookie)).status(),
                   is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(relaxedHandler.authenticate(DEFAULT_TENANT_ID, jwtRequest(JWT_CLOCK, accessToken, relaxedCookie)).status(),
                   is(SecurityResponse.SecurityStatus.SUCCESS));
    }

    @Test
    void testConfiguredClockSkewAvoidsPrematureRefresh() {
        JwkKeys keys = signingKeys();
        OidcConfig config = oidcConfigForJwt(keys).jwtTimeSkew(Duration.ofMinutes(2)).build();
        Tenant tenant = jwtTenant(config, keys);
        TenantAuthenticationHandler handler = new TenantAuthenticationHandler(config, tenant, false, false);
        String accessToken = futureToken(keys, "http://localhost:1234", "trusted");
        String refreshCookie = config.refreshTokenCookieHandler().createCookie("refresh").build().toString().split(";", 2)[0];

        AuthenticationResponse response = handler.authenticate(DEFAULT_TENANT_ID,
                                                               jwtRequest(JWT_CLOCK, accessToken, refreshCookie));

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        verify(tenant, never()).appWebClient();
    }

    @Test
    void testRefreshedAccessTokenUsesConfiguredClockSkew() {
        JwkKeys keys = signingKeys();
        OidcConfig config = oidcConfigForJwt(keys).jwtTimeSkew(Duration.ofMinutes(2)).build();
        Tenant tenant = jwtTenant(config, keys);
        SecurityTime clock = mock(SecurityTime.class);
        when(clock.get()).thenReturn(JWT_TIME.atZone(ZoneOffset.UTC));
        Instant refreshedAt = JWT_TIME.plusSeconds(300);
        String refreshedToken = futureToken(keys, "http://localhost:1234", "trusted", refreshedAt);
        WebClient client = mock(WebClient.class);
        HttpClientRequest refreshRequest = mock(HttpClientRequest.class);
        HttpClientResponse refreshResponse = mock(HttpClientResponse.class);
        URI tokenEndpoint = URI.create("http://localhost:1234/token");
        when(tenant.appWebClient()).thenReturn(client);
        when(tenant.tokenEndpointUri()).thenReturn(tokenEndpoint);
        when(client.post()).thenReturn(refreshRequest);
        when(refreshRequest.uri(tokenEndpoint)).thenReturn(refreshRequest);
        when(refreshRequest.header(HeaderValues.ACCEPT_JSON)).thenReturn(refreshRequest);
        when(refreshRequest.submit(any(Parameters.class))).thenReturn(refreshResponse);
        when(refreshResponse.status()).thenReturn(Status.OK_200);
        when(refreshResponse.as(JsonObject.class)).thenAnswer(_ -> {
            when(clock.get()).thenReturn(refreshedAt.atZone(ZoneOffset.UTC));
            return JsonObject.builder().set("access_token", refreshedToken).build();
        });
        Instant now = JWT_TIME;
        Jwt expiredJwt = Jwt.builder()
                .subject("user")
                .preferredUsername("user")
                .issuer("trusted")
                .addAudience("http://localhost:1234")
                .algorithm(JwkOctet.ALG_HS256)
                .keyId("test-key")
                .issueTime(now.minusSeconds(7200))
                .expirationTime(now.minusSeconds(3600))
                .build();
        String accessToken = SignedJwt.sign(expiredJwt, keys).tokenContent();
        String refreshCookie = config.refreshTokenCookieHandler().createCookie("refresh").build().toString().split(";", 2)[0];
        TenantAuthenticationHandler handler = new TenantAuthenticationHandler(config, tenant, false, false);

        AuthenticationResponse response = handler.authenticate(DEFAULT_TENANT_ID, jwtRequest(clock, accessToken, refreshCookie));

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        verify(refreshRequest).submit(any(Parameters.class));
        verify(refreshResponse).close();
    }

    private static JwkKeys signingKeys() {
        return JwkKeys.builder()
                .addKey(JwkOctet.create(JsonObject.builder()
                                               .set(Jwk.PARAM_KEY_TYPE, Jwk.KEY_TYPE_OCT)
                                               .set(Jwk.PARAM_KEY_ID, "test-key")
                                               .set(Jwk.PARAM_ALGORITHM, JwkOctet.ALG_HS256)
                                               .set(JwkOctet.PARAM_OCTET_KEY,
                                                    Base64.getUrlEncoder()
                                                            .encodeToString("test-secret".getBytes(StandardCharsets.UTF_8)))
                                               .build()))
                .build();
    }

    private static OidcConfig.Builder oidcConfigForJwt(JwkKeys keys) {
        return OidcConfig.builder()
                .clientId("test")
                .clientSecret("secret")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .frontendUri("http://localhost:1234")
                .useCookie(false)
                .useHeader(true)
                .redirect(false)
                .cookieEncryptionPassword("test-password".toCharArray())
                .signJwk(keys);
    }

    private static TenantConfig.Builder tenantConfigForJwt(String name) {
        return TenantConfig.tenantBuilder()
                .name(name)
                .clientId("test")
                .clientSecret("secret")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false);
    }

    private static AuthenticationResponse authenticateToken(OidcConfig oidcConfig,
                                                            TenantConfig tenantConfig,
                                                            JwkKeys keys,
                                                            String token) {
        Tenant tenant = jwtTenant(tenantConfig, keys);
        TenantAuthenticationHandler handler = new TenantAuthenticationHandler(oidcConfig, tenant, false, false);
        return handler.authenticate(DEFAULT_TENANT_ID, jwtRequest(JWT_CLOCK, token));
    }

    private static Tenant jwtTenant(TenantConfig tenantConfig, JwkKeys keys) {
        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(tenantConfig);
        when(tenant.signJwk()).thenReturn(keys);
        when(tenant.issuer()).thenReturn("trusted");
        return tenant;
    }

    private static ProviderRequest jwtRequest(SecurityTime clock, String accessToken, String... cookies) {
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder(clock)
                .targetUri(URI.create("http://localhost:1234/protected"))
                .header("Authorization", "bearer " + accessToken)
                .addAttribute("userIp", "127.0.0.1");
        if (cookies.length != 0) {
            environment.header(HeaderNames.COOKIE.defaultCase(), String.join("; ", cookies));
        }
        SecurityEnvironment env = environment.build();
        SecurityContext context = Security.builder().serverTime(clock).build().createContext("jwt-test");
        ProviderRequest request = mock(ProviderRequest.class);
        when(request.env()).thenReturn(env);
        when(request.securityContext()).thenReturn(context);
        when(request.endpointConfig()).thenReturn(EndpointConfig.builder().build());
        return request;
    }

    private static String futureToken(JwkKeys signingKeys, String audience, String issuer) {
        return futureToken(signingKeys, audience, issuer, JWT_TIME);
    }

    private static String futureToken(JwkKeys signingKeys, String audience, String issuer, Instant now) {
        Jwt jwt = Jwt.builder()
                .subject("user")
                .preferredUsername("user")
                .issuer(issuer)
                .addAudience(audience)
                .algorithm(JwkOctet.ALG_HS256)
                .keyId("test-key")
                .issueTime(now.plusSeconds(45))
                .expirationTime(now.plusSeconds(3600))
                .build();

        return SignedJwt.sign(jwt, signingKeys).tokenContent();
    }

    private static OidcConfig oidcConfig(RedirectAttemptCounterStrategy strategy) {
        return oidcConfig(strategy, false);
    }

    private static OidcConfig oidcConfig(RedirectAttemptCounterStrategy strategy, boolean useParam) {
        return OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .signJwk(TEST_KEYS)
                .frontendUriAllowList(frontendAllowList("http://localhost:1234"))
                .redirectAttemptCounterStrategy(strategy)
                .useParam(useParam)
                .build();
    }

    private static TenantAuthenticationHandler authenticationHandler(OidcConfig oidcConfig) {
        return authenticationHandler(oidcConfig, "http://localhost:1234/authorize");
    }

    private static TenantAuthenticationHandler authenticationHandler(OidcConfig oidcConfig, String authorizationEndpoint) {
        Tenant tenant = mock(Tenant.class);
        when(tenant.tenantConfig()).thenReturn(oidcConfig);
        when(tenant.authorizationEndpointUri()).thenReturn(authorizationEndpoint);
        return new TenantAuthenticationHandler(oidcConfig, tenant, false, true);
    }

    private static ProviderRequest bearerRequest(String token) {
        ProviderRequest providerRequest = mock(ProviderRequest.class);
        SecurityEnvironment securityEnvironment = SecurityEnvironment.builder()
                .header("Authorization", "bearer " + token)
                .targetUri(URI.create("http://localhost:1234/test"))
                .build();
        when(providerRequest.env()).thenReturn(securityEnvironment);
        when(providerRequest.securityContext()).thenReturn(Security.builder().build().createContext("test"));

        EndpointConfig endpointConfig = mock(EndpointConfig.class);
        when(endpointConfig.securityLevels()).thenReturn(List.of());
        when(providerRequest.endpointConfig()).thenReturn(endpointConfig);

        return providerRequest;
    }

    private static String attemptCookie(OidcConfig oidcConfig, String tenantId, String state, int attempt) {
        return attemptCookie(oidcConfig, tenantId, state, String.valueOf(attempt));
    }

    private static String attemptCookie(OidcConfig oidcConfig, String tenantId, String state, String attempt) {
        return RedirectAttemptCookie.name(oidcConfig, tenantId, state) + "=" + attempt;
    }

    private static ProviderRequest requestWithCookies(String... cookies) {
        return requestWithUri(URI.create("http://localhost:1234/test"), cookies);
    }

    private static ProviderRequest requestWithUri(URI targetUri, String... cookies) {
        return requestWithUris(targetUri, targetUri.getRawAuthority(), cookies);
    }

    private static ProviderRequest requestWithUris(URI requestedUri, String host, String... cookies) {
        ProviderRequest providerRequest = mock(ProviderRequest.class);
        SecurityEnvironment.Builder environment = SecurityEnvironment.builder()
                .targetUri(requestedUri)
                .header(HeaderNames.HOST.defaultCase(), host);
        for (String cookie : cookies) {
            environment.header(HeaderNames.COOKIE.defaultCase(), cookie);
        }
        when(providerRequest.env()).thenReturn(environment.build());
        EndpointConfig endpointConfig = mock(EndpointConfig.class);
        when(endpointConfig.securityLevels()).thenReturn(List.of());
        when(providerRequest.endpointConfig()).thenReturn(endpointConfig);
        return providerRequest;
    }

    private static AllowList frontendAllowList(String... origins) {
        var builder = AllowList.builder();
        for (String origin : origins) {
            builder.addAllowed(origin);
        }
        return builder.build();
    }

    private static OidcConfig.Builder redirectConfig() {
        return OidcConfig.builder()
                .clientId("test")
                .clientSecret("123")
                .identityUri(URI.create("http://localhost:1234"))
                .oidcMetadataWellKnown(false)
                .redirectAttemptCounterStrategy(NONE);
    }

}
