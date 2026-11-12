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

package io.helidon.security.providers.oidc;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.helidon.common.Errors;
import io.helidon.common.LazyValue;
import io.helidon.common.parameters.Parameters;
import io.helidon.common.types.TypeName;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpException;
import io.helidon.http.SetCookie;
import io.helidon.http.Status;
import io.helidon.json.JsonArray;
import io.helidon.json.JsonObject;
import io.helidon.json.JsonParser;
import io.helidon.json.JsonString;
import io.helidon.json.JsonValue;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.EndpointConfig;
import io.helidon.security.Grant;
import io.helidon.security.Principal;
import io.helidon.security.ProviderRequest;
import io.helidon.security.Role;
import io.helidon.security.Security;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityException;
import io.helidon.security.SecurityLevel;
import io.helidon.security.SecurityResponse;
import io.helidon.security.Subject;
import io.helidon.security.abac.scope.ScopeValidator;
import io.helidon.security.jwt.EncryptedJwt;
import io.helidon.security.jwt.Jwt;
import io.helidon.security.jwt.JwtException;
import io.helidon.security.jwt.JwtHeaders;
import io.helidon.security.jwt.JwtUtil;
import io.helidon.security.jwt.JwtValidator;
import io.helidon.security.jwt.SignedJwt;
import io.helidon.security.jwt.jwk.JwkKeys;
import io.helidon.security.providers.common.TokenCredential;
import io.helidon.security.providers.oidc.common.OidcConfig;
import io.helidon.security.providers.oidc.common.PkceChallengeMethod;
import io.helidon.security.providers.oidc.common.RedirectAttemptCounterStrategy;
import io.helidon.security.providers.oidc.common.Tenant;
import io.helidon.security.providers.oidc.common.TenantConfig;
import io.helidon.security.util.TokenHandler;
import io.helidon.webclient.api.HttpClientRequest;
import io.helidon.webclient.api.HttpClientResponse;
import io.helidon.webclient.api.WebClient;

import static io.helidon.security.providers.oidc.common.spi.TenantConfigFinder.DEFAULT_TENANT_ID;

/**
 * Authentication handler.
 */
class TenantAuthenticationHandler {
    private static final System.Logger LOGGER = System.getLogger(TenantAuthenticationHandler.class.getName());
    private static final TokenHandler PARAM_HEADER_HANDLER = TokenHandler.forHeader(OidcConfig.PARAM_HEADER_NAME);
    private static final TokenHandler PARAM_ID_HEADER_HANDLER = TokenHandler.forHeader(OidcConfig.PARAM_ID_HEADER_NAME);
    private static final LazyValue<SecureRandom> RANDOM = LazyValue.create(SecureRandom::new);

    private final boolean optional;
    private final OidcConfig oidcConfig;
    private final TenantConfig tenantConfig;
    private final Duration jwtTimeSkew;
    private final Tenant tenant;
    private final boolean useJwtGroups;
    private final String jwtGroupsPath;
    private final String jwtGroupsSeparator;
    private final BiFunction<SignedJwt, Errors.Collector, Errors.Collector> jwtValidator;
    private final BiConsumer<StringBuilder, String> scopeAppender;
    private final Pattern attemptPattern;

    TenantAuthenticationHandler(OidcConfig oidcConfig, Tenant tenant, boolean useJwtGroups, boolean optional) {
        this(oidcConfig, tenant, useJwtGroups, OidcProvider.DEFAULT_JWT_GROUPS_PATH, null, optional);
    }

    TenantAuthenticationHandler(OidcConfig oidcConfig,
                                Tenant tenant,
                                boolean useJwtGroups,
                                String jwtGroupsPath,
                                String jwtGroupsSeparator,
                                boolean optional) {
        this.oidcConfig = oidcConfig;
        this.tenant = tenant;
        this.tenantConfig = tenant.tenantConfig();
        Duration effectiveTimeSkew = tenantConfig.jwtTimeSkew()
                .or(() -> oidcConfig.jwtTimeSkew())
                .orElse(OidcConfig.DEFAULT_JWT_TIME_SKEW);
        if (effectiveTimeSkew.isNegative() || effectiveTimeSkew.compareTo(OidcConfig.MAX_JWT_TIME_SKEW) > 0) {
            throw new IllegalArgumentException("jwt-time-skew must be between PT0S and PT5M");
        }
        this.jwtTimeSkew = effectiveTimeSkew;
        this.useJwtGroups = useJwtGroups;
        this.jwtGroupsPath = jwtGroupsPath;
        this.jwtGroupsSeparator = jwtGroupsSeparator;
        this.optional = optional;

        attemptPattern = Pattern.compile(".*?" + oidcConfig.redirectAttemptParam() + "=(\\d+).*");
        if (tenantConfig.validateJwtWithJwk()) {
            this.jwtValidator = (signedJwt, collector) -> {
                JwkKeys jwk = tenant.signJwk();
                Errors errors = signedJwt.verifySignature(jwk);
                errors.forEach(errorMessage -> {
                    switch (errorMessage.getSeverity()) {
                    case FATAL:
                        collector.fatal(errorMessage.getSource(), errorMessage.getMessage());
                        break;
                    case WARN:
                        collector.warn(errorMessage.getSource(), errorMessage.getMessage());
                        break;
                    case HINT:
                    default:
                        collector.hint(errorMessage.getSource(), errorMessage.getMessage());
                        break;
                    }
                });
                return collector;
            };
        } else {
            this.jwtValidator = (signedJwt, collector) -> {
                Parameters.Builder form = Parameters.builder("oidc-form-params")
                        .add("token", signedJwt.tokenContent());

                HttpClientRequest post = tenant.appWebClient()
                        .post()
                        .uri(tenant.introspectUri())
                        .header(HeaderValues.ACCEPT_JSON)
                        .headers(it -> it.add(HeaderNames.CACHE_CONTROL, "no-cache, no-store, must-revalidate"));

                OidcUtil.updateRequest(OidcConfig.RequestType.INTROSPECT_JWT, tenantConfig, form, post);

                try (HttpClientResponse response = post.submit(form.build())) {
                    if (response.status().family() == Status.Family.SUCCESSFUL) {
                        try {
                            JsonObject jsonObject = response.as(JsonObject.class);
                            if (!jsonObject.booleanValue("active")
                                    .orElseThrow(() -> new IllegalStateException("JSON field \"active\" must be defined"))) {
                                collector.fatal(jsonObject, "Token is not active");
                            }
                        } catch (Exception e) {
                            collector.fatal(e, "Failed to validate token, request failed: "
                                    + "Failed to read JSON from response");
                        }
                    } else {
                        String message;
                        try {
                            message = response.as(String.class);
                            collector.fatal(response.status(),
                                            "Failed to validate token, response " + "status: " + response.status() + ", "
                                                    + "entity: " + message);
                        } catch (Exception e) {
                            collector.fatal(e, "Failed to validate token, request failed: Failed to process error entity");
                        }
                    }
                } catch (Exception e) {
                    collector.fatal(e, "Failed to validate token, request failed: Failed to invoke request");
                }
                return collector;
            };
        }
        // clean the scope audience - must end with / if exists
        String configuredScopeAudience = tenantConfig.scopeAudience();
        if (configuredScopeAudience == null || configuredScopeAudience.isEmpty()) {
            this.scopeAppender = StringBuilder::append;
        } else {
            if (configuredScopeAudience.endsWith("/")) {
                this.scopeAppender = (stringBuilder, scope) -> stringBuilder.append(configuredScopeAudience).append(scope);
            } else {
                this.scopeAppender = (stringBuilder, scope) -> stringBuilder.append(configuredScopeAudience)
                        .append("/")
                        .append(scope);
            }
        }
    }

    AuthenticationResponse authenticate(String tenantId, ProviderRequest providerRequest) {
        /*
        1. Get id token from request - if available, validate it and process access token
        2. If not - skip to access token validation directly
         */
        Optional<String> idToken = Optional.empty();
        try {
            if (oidcConfig.useParam()) {
                idToken = idToken.or(() -> PARAM_ID_HEADER_HANDLER.extractToken(providerRequest.env().headers()));
                if (idToken.isEmpty()) {
                    idToken = idToken.or(() -> providerRequest.env()
                            .queryParams()
                            .first(oidcConfig.idTokenParamName()).asOptional());
                }
            }
            if (oidcConfig.useCookie() && idToken.isEmpty()) {
                try {
                    // only do this for cookies
                    Optional<String> cookie = oidcConfig.idTokenCookieHandler()
                            .findCookie(providerRequest.env().headers());
                    if (cookie.isPresent()) {
                        String idTokenValue = cookie.get();
                        return validateIdToken(tenantId, providerRequest, idTokenValue);
                    }
                } catch (Exception e) {
                    if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                        LOGGER.log(System.Logger.Level.DEBUG, "Invalid id token in cookie", e);
                    }
                    return errorResponse(providerRequest,
                                         Status.UNAUTHORIZED_401,
                                         null,
                                         "Invalid id token",
                                         tenantId);
                }
            }
        } catch (SecurityException e) {
            LOGGER.log(System.Logger.Level.DEBUG, "Failed to extract token from one of the configured locations", e);
            return failOrAbstain("Failed to extract one of the configured tokens" + e);
        }
        if (idToken.isPresent()) {
            return validateIdToken(tenantId, providerRequest, idToken.get());
        } else {
            return processAccessToken(tenantId, providerRequest, null);
        }

    }

    private AuthenticationResponse processAccessToken(String tenantId, ProviderRequest providerRequest, Jwt idToken) {
        /*
        Access token is mandatory!
        1. Get access token from request - if available, validate it and continue
        2. If not - Redirect to login page
         */
        List<String> missingLocations = new LinkedList<>();

        Optional<String> token = Optional.empty();
        try {
            if (oidcConfig.useHeader()) {
                token = token.or(() -> oidcConfig.headerHandler().extractToken(providerRequest.env().headers()));

                if (token.isEmpty()) {
                    missingLocations.add("header");
                }
            }

            if (oidcConfig.useParam()) {
                token = token.or(() -> PARAM_HEADER_HANDLER.extractToken(providerRequest.env().headers()));

                if (token.isEmpty()) {
                    token = token.or(() -> providerRequest.env().queryParams().first(oidcConfig.paramName()).asOptional());
                }

                if (token.isEmpty()) {
                    missingLocations.add("query-param");
                }
            }

            if (oidcConfig.useCookie()) {
                if (token.isEmpty()) {
                    try {
                        // only do this for cookies
                        Optional<String> cookie = oidcConfig.tokenCookieHandler()
                                .findCookie(providerRequest.env().headers());
                        if (cookie.isEmpty()) {
                            missingLocations.add("cookie");
                        } else {
                            String tokenValue = cookie.get();
                            String decodedJson = new String(Base64.getDecoder().decode(tokenValue), StandardCharsets.UTF_8);
                            JsonObject jsonObject = JsonParser.create(decodedJson).readJsonObject();
                            if (oidcConfig.accessTokenIpCheck()) {
                                Object userIp = providerRequest.env().abacAttribute("userIp").orElseThrow();
                                String remotePeer = jsonObject.stringValue("remotePeer")
                                        .orElseThrow(() -> new IllegalStateException("JSON field \"remotePeer\""
                                                                                             + " must be defined"));
                                if (!remotePeer.equals(userIp)) {
                                    if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                                        LOGGER.log(System.Logger.Level.DEBUG,
                                                   "Current peer IP does not match the one this access token was issued for");
                                    }
                                    return errorResponse(providerRequest,
                                                         Status.UNAUTHORIZED_401,
                                                         "peer_host_mismatch",
                                                         "Peer host access token mismatch",
                                                         tenantId);
                                }
                            }
                            String accessToken = jsonObject.stringValue("accessToken")
                                    .orElseThrow(() -> new IllegalStateException("JSON field \"accessToken\""
                                                                                         + " must be defined"));
                            return validateAccessToken(tenantId,
                                                       providerRequest,
                                                       accessToken,
                                                       idToken);
                        }
                    } catch (Exception e) {
                        if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                            LOGGER.log(System.Logger.Level.DEBUG, "Invalid access token in cookie", e);
                        }
                        return errorResponse(providerRequest,
                                             Status.UNAUTHORIZED_401,
                                             null,
                                             "Invalid access token",
                                             tenantId);
                    }
                }
            }
        } catch (SecurityException e) {
            LOGGER.log(System.Logger.Level.DEBUG, "Failed to extract access token from one of the configured locations", e);
            return failOrAbstain("Failed to extract one of the configured tokens" + e);
        }

        if (token.isPresent()) {
            return validateAccessToken(tenantId, providerRequest, token.get(), idToken);
        } else {
            LOGGER.log(System.Logger.Level.DEBUG, () -> "Missing access token, could not find in either of: " + missingLocations);
            return errorResponse(providerRequest,
                                 Status.UNAUTHORIZED_401,
                                 null,
                                 "Missing access token, could not find in either of: " + missingLocations,
                                 tenantId);
        }
    }

    private Set<String> expectedScopes(ProviderRequest request) {

        Set<String> result = new HashSet<>();

        for (SecurityLevel securityLevel : request.endpointConfig().securityLevels()) {
            var expectedScopes = securityLevel.combineAnnotations(TypeName.create(ScopeValidator.Scopes.class),
                                                                  EndpointConfig.AnnotationScope
                                                                          .values());
            expectedScopes.stream()
                    .map(it -> it.annotationValues().orElseGet(List::of))
                    .flatMap(List::stream)
                    .map(it -> it.stringValue().orElse(""))
                    .forEach(result::add);

            var expectedScopeAnnotations = securityLevel.combineAnnotations(TypeName.create(ScopeValidator.Scope.class),
                                                                            EndpointConfig.AnnotationScope
                                                                                    .values());

            expectedScopeAnnotations.stream()
                    .map(it -> it.value().orElse(""))
                    .forEach(result::add);
        }

        return result;
    }

    private AuthenticationResponse errorResponse(ProviderRequest providerRequest,
                                                 Status status,
                                                 String code,
                                                 String description,
                                                 String tenantId) {
        if (oidcConfig.shouldRedirect()) {
            // make sure we do not exceed redirect limit
            String origUri = origUri(providerRequest);
            RedirectAttemptCounterStrategy counterStrategy = oidcConfig.redirectAttemptCounterStrategy();
            int redirectAttempt = 0;
            if (counterStrategy != RedirectAttemptCounterStrategy.NONE) {
                redirectAttempt = redirectAttempt(providerRequest, tenantId, origUri);
                if (redirectAttempt >= oidcConfig.maxRedirects()) {
                    return errorResponseNoRedirect(code, description, status, tenantId, origUri);
                }
            }
            String state = generateRandomString();
            String pkceVerifier = oidcConfig.pkceEnabled() ? generateCodeVerifier() : "";

            Set<String> expectedScopes = expectedScopes(providerRequest);

            StringBuilder scopes = new StringBuilder(tenantConfig.baseScopes());

            for (String expectedScope : expectedScopes) {
                if (!scopes.isEmpty()) {
                    // space after base scopes
                    scopes.append(' ');
                }
                String scope = expectedScope;
                if (scope.startsWith("/")) {
                    scope = scope.substring(1);
                }
                scopeAppender.accept(scopes, scope);
            }

            String scopeString;
            scopeString = URLEncoder.encode(scopes.toString(), StandardCharsets.UTF_8);

            String authorizationEndpoint = tenant.authorizationEndpointUri();
            String authorizationQuery = URI.create(authorizationEndpoint).getRawQuery();
            String querySeparator = "?";
            if (authorizationQuery != null) {
                querySeparator = authorizationQuery.isEmpty() || authorizationQuery.endsWith("&") ? "" : "&";
            }
            String nonce = UUID.randomUUID().toString();
            String redirectUri;
            try {
                if (DEFAULT_TENANT_ID.equals(tenantId)) {
                    redirectUri = encode(redirectUri(providerRequest.env()));
                } else {
                    redirectUri = encode(redirectUri(providerRequest.env()) + "?"
                                                 + encode(oidcConfig.tenantParamName()) + "=" + encode(tenantId));
                }
            } catch (HttpException e) {
                return AuthenticationResponse.builder()
                        .status(SecurityResponse.SecurityStatus.FAILURE_FINISH)
                        .statusCode(e.status().code())
                        .responseHeaders(e.headers().toMap())
                        .description(e.getMessage())
                        .build();
            }

            String queryString = querySeparator + "client_id=" + tenantConfig.clientId() + "&"
                    + "response_type=code&"
                    + "redirect_uri=" + redirectUri + "&"
                    + "scope=" + scopeString + "&"
                    + "nonce=" + nonce + "&"
                    + "state=" + state;

            if (oidcConfig.pkceEnabled()) {
                PkceChallengeMethod pkceChallengeMethod = oidcConfig.pkceChallengeMethod();
                String codeChallenge = pkceChallengeMethod.transform(pkceVerifier);
                queryString += "&"
                        + "code_challenge=" + codeChallenge + "&"
                        + "code_challenge_method=" + pkceChallengeMethod.method();
            }

            JsonObject stateJson = JsonObject.builder()
                    .set("originalUri", origUri)
                    .set("state", state)
                    .set("nonce", nonce)
                    .set("pkceVerifier", pkceVerifier)
                    .build();

            String stateBase64 = Base64.getEncoder().encodeToString(stateJson.toString().getBytes(StandardCharsets.UTF_8));
            SetCookie cookie = oidcConfig.stateCookieHandler().createCookie(stateBase64).build();
            List<String> responseCookies = new ArrayList<>();
            responseCookies.add(cookie.toString());
            if (counterStrategy == RedirectAttemptCounterStrategy.COOKIE) {
                responseCookies.add(RedirectAttemptCookie.create(oidcConfig, tenantId, origUri, redirectAttempt + 1)
                                            .toString());
            }

            // must redirect
            return AuthenticationResponse
                    .builder()
                    .status(SecurityResponse.SecurityStatus.FAILURE_FINISH)
                    .statusCode(Status.TEMPORARY_REDIRECT_307.code())
                    .responseHeader(HeaderNames.SET_COOKIE.defaultCase(), responseCookies)
                    .description("Redirecting to identity server: " + description)
                    .responseHeader("Location", authorizationEndpoint + queryString)
                    .build();
        } else {
            return errorResponseNoRedirect(code, description, status);
        }
    }

    private String redirectUri(SecurityEnvironment env) {
        String frontendUri = OidcUtil.frontendUri(oidcConfig, tenantConfig, () -> OidcUtil.requestedUri(env));
        return oidcConfig.redirectUriWithHost(frontendUri);
    }

    private AuthenticationResponse failOrAbstain(String message) {
        if (optional) {
            return AuthenticationResponse.builder()
                    .status(SecurityResponse.SecurityStatus.ABSTAIN)
                    .description(message)
                    .build();
        } else {
            return AuthenticationResponse.builder()
                    .status(AuthenticationResponse.SecurityStatus.FAILURE)
                    .description(message)
                    .build();
        }
    }

    private AuthenticationResponse errorResponseNoRedirect(String code, String description, Status status) {
        return errorResponseNoRedirect(code, description, status, null, null);
    }

    private AuthenticationResponse errorResponseNoRedirect(String code,
                                                           String description,
                                                           Status status,
                                                           String tenantId,
                                                           String state) {
        if (optional) {
            return noRedirectResponse(AuthenticationResponse.builder()
                    .status(SecurityResponse.SecurityStatus.ABSTAIN)
                    .description(description), tenantId, state);
        }
        if (null == code) {
            return noRedirectResponse(AuthenticationResponse.builder()
                    .status(SecurityResponse.SecurityStatus.FAILURE)
                    .statusCode(Status.UNAUTHORIZED_401.code())
                    .responseHeader(HeaderNames.WWW_AUTHENTICATE.defaultCase(),
                                    "Bearer realm=\"" + tenantConfig.realm() + "\"")
                    .description(description), tenantId, state);
        } else {
            return noRedirectResponse(AuthenticationResponse.builder()
                    .status(SecurityResponse.SecurityStatus.FAILURE)
                    .statusCode(status.code())
                    .responseHeader(HeaderNames.WWW_AUTHENTICATE.defaultCase(), errorHeader(code, description))
                    .description(description), tenantId, state);
        }
    }

    private AuthenticationResponse noRedirectResponse(AuthenticationResponse.Builder builder,
                                                      String tenantId,
                                                      String state) {
        if (oidcConfig.redirectAttemptCounterStrategy() == RedirectAttemptCounterStrategy.COOKIE && state != null) {
            builder.responseHeader(HeaderNames.SET_COOKIE.defaultCase(),
                                   RedirectAttemptCookie.remove(oidcConfig, tenantId, state).toString());
        }
        return builder.build();
    }

    int redirectAttempt(ProviderRequest providerRequest, String tenantId, String state) {
        RedirectAttemptCounterStrategy strategy = oidcConfig.redirectAttemptCounterStrategy();
        switch (strategy) {
        case NONE:
            return 0;
        case PARAM:
            return redirectAttemptParam(state);
        case COOKIE:
            return redirectAttemptCookie(providerRequest, tenantId, state);
        default:
            throw new IllegalStateException("Unsupported redirect attempt counter strategy: " + strategy);
        }
    }

    private int redirectAttemptParam(String state) {
        if (state.contains("?")) {
            // there are parameters
            Matcher matcher = attemptPattern.matcher(state);
            if (matcher.matches()) {
                return Integer.parseInt(matcher.group(1));
            }
        }

        return 1;
    }

    private int redirectAttemptCookie(ProviderRequest providerRequest, String tenantId, String state) {
        return RedirectAttemptCookie.find(oidcConfig, providerRequest.env().headers(), tenantId, state)
                .map(this::parseRedirectAttemptCookie)
                .orElse(0);
    }

    private int parseRedirectAttemptCookie(String value) {
        try {
            int attempt = Integer.parseInt(value);
            if (attempt > 0) {
                return attempt;
            }
            LOGGER.log(System.Logger.Level.DEBUG, "Invalid OIDC redirect attempt cookie value");
            return oidcConfig.maxRedirects();
        } catch (NumberFormatException e) {
            LOGGER.log(System.Logger.Level.DEBUG, "Invalid OIDC redirect attempt cookie value", e);
            return oidcConfig.maxRedirects();
        }
    }

    private String errorHeader(String code, String description) {
        return "Bearer realm=\"" + tenantConfig.realm() + "\", error=\"" + code + "\", error_description=\"" + description + "\"";
    }

    String origUri(ProviderRequest providerRequest) {
        List<String> origUri = providerRequest.env().headers()
                .getOrDefault(Security.HEADER_ORIG_URI, List.of());

        if (!origUri.isEmpty()) {
            Optional<String> localUri = OidcUtil.localRedirectUri(origUri.getFirst());
            if (localUri.isPresent()) {
                return localUri.get();
            }
        }

        URI targetUri = providerRequest.env().targetUri();
        String query = targetUri.getRawQuery();
        String path = targetUri.getRawPath();
        if (query == null || query.isEmpty()) {
            return path;
        } else {
            return path + "?" + query;
        }
    }

    private String encode(String state) {
        return URLEncoder.encode(state, StandardCharsets.UTF_8);
    }

    private AuthenticationResponse validateIdToken(String tenantId, ProviderRequest providerRequest, String idToken) {
        JwtHeaders jwtHeaders = JwtHeaders.parseToken(idToken);
        SignedJwt signedJwt;
        try {
            if (jwtHeaders.encryption().isPresent()) {
                if (tenantConfig.contentKeyDecryptionKeys().isEmpty()
                        || tenantConfig.contentKeyDecryptionKeys().get().keys().isEmpty()) {
                    if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                        LOGGER.log(System.Logger.Level.DEBUG, "There are no content key decryption keys configured "
                                + "for the tenant: " + tenantId);
                    }
                    return AuthenticationResponse.failed("Failed to decrypt ID Token");
                }
                EncryptedJwt encryptedJwt = EncryptedJwt.parseToken(jwtHeaders, idToken);
                JwkKeys jwkKeys = tenantConfig.contentKeyDecryptionKeys().get();
                signedJwt = encryptedJwt.decrypt(jwkKeys, jwkKeys.keys().getFirst());
            } else {
                signedJwt = SignedJwt.parseToken(idToken);
            }
        } catch (Exception e) {
            //invalid token
            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                LOGGER.log(System.Logger.Level.DEBUG, "Could not parse inbound id token", e);
            }
            return AuthenticationResponse.failed("Invalid id token", e);
        }

        try {
            Errors errors;
            if (oidcConfig.idTokenSignatureValidation()) {
                errors = jwtValidator.apply(signedJwt, Errors.collector()).collect();
            } else {
                errors = Errors.collector().collect();
            }
            Jwt jwt = signedJwt.getJwt();

            JwtValidator.Builder jwtValidatorBuilder = JwtValidator.builder()
                    .addDefaultTimeValidators(providerRequest.securityContext().serverTime().get().toInstant(),
                                              jwtTimeSkew,
                                              false)
                    .addCriticalValidator()
                    .addUserPrincipalValidator()
                    .addAudienceValidator(tenantConfig.clientId());

            if (tenant.issuer() != null) {
                jwtValidatorBuilder.addIssuerValidator(tenant.issuer());
            }

            JwtValidator jwtValidation = jwtValidatorBuilder.build();
            Errors validationErrors = jwtValidation.validate(jwt);

            if (errors.isValid() && validationErrors.isValid()) {
                return processAccessToken(tenantId, providerRequest, jwt);
            } else {
                if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                    errors.log(LOGGER);
                    validationErrors.log(LOGGER);
                }
                return errorResponse(providerRequest,
                                     Status.UNAUTHORIZED_401,
                                     "invalid_id_token",
                                     "Id token not valid",
                                     tenantId);
            }
        } catch (Exception e) {
            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                LOGGER.log(System.Logger.Level.DEBUG, "Failed to validate request", e);
            }
            return AuthenticationResponse.failed("Failed to validate JWT", e);
        }
    }

    private AuthenticationResponse validateAccessToken(String tenantId,
                                                       ProviderRequest providerRequest,
                                                       String token,
                                                       Jwt idToken) {
        JwtHeaders jwtHeaders = JwtHeaders.parseToken(token);
        SignedJwt signedJwt;
        try {
            if (jwtHeaders.encryption().isPresent()) {
                if (tenantConfig.contentKeyDecryptionKeys().isEmpty()
                        || tenantConfig.contentKeyDecryptionKeys().get().keys().isEmpty()) {
                    if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                        LOGGER.log(System.Logger.Level.DEBUG, "There are no content key decryption keys configured "
                                + "for the tenant: " + tenantId);
                    }
                    return AuthenticationResponse.failed("Failed to decrypt Access Token");
                }
                EncryptedJwt encryptedJwt = EncryptedJwt.parseToken(jwtHeaders, token);
                JwkKeys jwkKeys = tenantConfig.contentKeyDecryptionKeys().get();
                signedJwt = encryptedJwt.decrypt(jwkKeys, jwkKeys.keys().getFirst());
            } else {
                signedJwt = SignedJwt.parseToken(token);
            }
        } catch (Exception e) {
            //invalid token
            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                LOGGER.log(System.Logger.Level.DEBUG, "Could not parse inbound token", e);
            }
            return AuthenticationResponse.failed("Invalid token", e);
        }

        try {
            Errors.Collector collector;
            if (oidcConfig.tokenSignatureValidation()) {
                collector = jwtValidator.apply(signedJwt, Errors.collector());
            } else {
                collector = Errors.collector();
            }
            Errors timeErrors = JwtValidator.builder()
                    .addDefaultTimeValidators(providerRequest.securityContext().serverTime().get().toInstant(),
                                              jwtTimeSkew,
                                              false)
                    .build()
                    .validate(signedJwt.getJwt());
            if (timeErrors.isValid()) {
                return processValidationResult(providerRequest, signedJwt, idToken, tenantId, collector);
            } else {
                //Access token expired, we should attempt to refresh it
                Optional<String> refreshToken = oidcConfig.refreshTokenCookieHandler()
                        .findCookie(providerRequest.env().headers());
                //If we have no refresh token to use. Continue with evaluation and reuse failure mechanism.
                return refreshToken.map(refreshTokenValue -> refreshAccessToken(providerRequest,
                                                                                refreshTokenValue,
                                                                                idToken,
                                                                                tenantId))
                        .orElseGet(() -> processValidationResult(providerRequest, signedJwt, idToken, tenantId, collector));
            }
        } catch (Exception e) {
            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                LOGGER.log(System.Logger.Level.DEBUG, "Failed to validate request", e);
            }
            return AuthenticationResponse.failed("Failed to validate JWT", e);
        }
    }

    private AuthenticationResponse refreshAccessToken(ProviderRequest providerRequest,
                                                      String refreshTokenString,
                                                      Jwt idToken,
                                                      String tenantId) {
        try {
            WebClient webClient = tenant.appWebClient();
            Parameters.Builder form = Parameters.builder("oidc-form-params")
                    .add("grant_type", "refresh_token")
                    .add("refresh_token", refreshTokenString)
                    .add("client_id", tenantConfig.clientId());

            HttpClientRequest post = webClient.post()
                    .uri(tenant.tokenEndpointUri())
                    .header(HeaderValues.ACCEPT_JSON);

            try (HttpClientResponse response = post.submit(form.build())) {
                if (response.status().family() == Status.Family.SUCCESSFUL) {
                    try {
                        JsonObject jsonObject = response.as(JsonObject.class);
                        String accessToken = jsonObject.stringValue("access_token")
                                .orElseThrow(() -> new IllegalStateException("JSON field \"access_token\""
                                                                                     + " must be defined"));
                        String refreshToken = jsonObject.stringValue("refresh_token").orElse(null);

                        SignedJwt signedAccessToken;
                        try {
                            signedAccessToken = SignedJwt.parseToken(accessToken);
                        } catch (Exception e) {
                            //invalid token
                            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                                LOGGER.log(System.Logger.Level.DEBUG, "Could not parse refreshed access token", e);
                            }
                            return AuthenticationResponse.failed("Invalid access token", e);
                        }
                        Errors.Collector newAccessTokenCollector = jwtValidator.apply(signedAccessToken, Errors.collector());
                        Object remotePeer = providerRequest.env().abacAttribute("userIp").orElseThrow();

                        JsonObject accessTokenCookie = JsonObject.builder()
                                .set("accessToken", signedAccessToken.tokenContent())
                                .set("remotePeer", remotePeer.toString())
                                .build();
                        String base64 = Base64.getEncoder()
                                .encodeToString(accessTokenCookie.toString().getBytes(StandardCharsets.UTF_8));

                        List<String> setCookieParts = new ArrayList<>();
                        setCookieParts.add(oidcConfig.tokenCookieHandler()
                                                   .createCookie(base64)
                                                   .build()
                                                   .toString());
                        if (refreshToken != null) {
                            setCookieParts.add(oidcConfig.refreshTokenCookieHandler()
                                                       .createCookie(refreshToken)
                                                       .build()
                                                       .toString());
                        }
                        return processValidationResult(providerRequest,
                                                       signedAccessToken,
                                                       idToken,
                                                       tenantId,
                                                       newAccessTokenCollector,
                                                       setCookieParts);
                    } catch (Exception e) {
                        return errorResponse(providerRequest,
                                             Status.UNAUTHORIZED_401,
                                             "refresh_access_token_failure",
                                             "Failed to refresh access token",
                                             tenantId);
                    }
                } else {
                    String message;
                    try {
                        message = response.as(String.class);
                        return errorResponse(providerRequest,
                                             Status.UNAUTHORIZED_401,
                                             "access_token_refresh_failed",
                                             "Failed to refresh access token. Response status was: "
                                                     + response.status() + " "
                                                     + "with message: " + message,
                                             tenantId);
                    } catch (Exception e) {
                        return AuthenticationResponse.failed(
                                "Failed to refresh access token, request failed: Failed to process error entity",
                                e);
                    }
                }
            } catch (Exception e) {
                return AuthenticationResponse.failed(
                        "Failed to refresh access token, request failed: Failed to invoke request",
                        e);
            }
        } catch (Exception e) {
            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                LOGGER.log(System.Logger.Level.DEBUG, "Failed to validate refresh token", e);
            }
            return AuthenticationResponse.failed("Failed to validate refresh token", e);
        }
    }

    private AuthenticationResponse processValidationResult(ProviderRequest providerRequest,
                                                           SignedJwt signedJwt,
                                                           Jwt idToken,
                                                           String tenantId,
                                                           Errors.Collector collector) {
        return processValidationResult(providerRequest, signedJwt, idToken, tenantId, collector, List.of());
    }

    private AuthenticationResponse processValidationResult(ProviderRequest providerRequest,
                                                           SignedJwt signedJwt,
                                                           Jwt idToken,
                                                           String tenantId,
                                                           Errors.Collector collector,
                                                           List<String> cookies) {
        Jwt jwt = signedJwt.getJwt();
        Errors errors = collector.collect();
        JwtValidator.Builder jwtValidatorBuilder = JwtValidator.builder()
                .addDefaultTimeValidators(providerRequest.securityContext().serverTime().get().toInstant(),
                                          jwtTimeSkew,
                                          false)
                .addCriticalValidator()
                .addUserPrincipalValidator();
        if (tenant.issuer() != null) {
            jwtValidatorBuilder.addIssuerValidator(tenant.issuer());
        }
        if (tenantConfig.checkAudience()) {
            jwtValidatorBuilder.addAudienceValidator(tenantConfig.audience());
        }
        JwtValidator jwtValidation = jwtValidatorBuilder.build();
        Errors validationErrors = jwtValidation.validate(jwt);

        if (errors.isValid() && validationErrors.isValid()) {

            errors.log(LOGGER);
            Subject subject;
            try {
                subject = buildSubject(jwt, signedJwt, idToken);
            } catch (JwtException e) {
                return errorResponse(providerRequest,
                                     Status.UNAUTHORIZED_401,
                                     "invalid_token",
                                     e.getMessage(),
                                     tenantId);
            }

            Set<String> scopes = subject.grantsByType("scope")
                    .stream()
                    .map(Grant::getName)
                    .collect(Collectors.toSet());

            // make sure we have the correct scopes
            Set<String> expectedScopes = expectedScopes(providerRequest);
            List<String> missingScopes = new LinkedList<>();
            for (String expectedScope : expectedScopes) {
                if (!scopes.contains(expectedScope)) {
                    missingScopes.add(expectedScope);
                }
            }

            if (missingScopes.isEmpty()) {
                AuthenticationResponse.Builder response = AuthenticationResponse.builder()
                        .status(SecurityResponse.SecurityStatus.SUCCESS)
                        .user(subject);

                List<String> responseCookies = successCookies(cookies, providerRequest, tenantId);
                if (responseCookies.isEmpty()) {
                    return response.build();
                } else {
                    return response
                            .responseHeader(HeaderNames.SET_COOKIE.defaultCase(), responseCookies)
                            .build();
                }
            } else {
                return errorResponse(providerRequest,
                                     Status.FORBIDDEN_403,
                                     "insufficient_scope",
                                     "Scopes " + missingScopes + " are missing",
                                     tenantId);
            }
        } else {
            if (LOGGER.isLoggable(System.Logger.Level.DEBUG)) {
                // only log errors when details requested
                errors.log(LOGGER);
                validationErrors.log(LOGGER);
            }
            return errorResponse(providerRequest,
                                 Status.UNAUTHORIZED_401,
                                 "invalid_token",
                                 "Token not valid",
                                 tenantId);
        }
    }

    List<String> successCookies(List<String> cookies, ProviderRequest providerRequest, String tenantId) {
        if (oidcConfig.redirectAttemptCounterStrategy() != RedirectAttemptCounterStrategy.COOKIE) {
            return cookies;
        }
        String originalUri = origUri(providerRequest);
        if (RedirectAttemptCookie.find(oidcConfig, providerRequest.env().headers(), tenantId, originalUri).isEmpty()) {
            return cookies;
        }
        List<String> responseCookies = new ArrayList<>(cookies);
        responseCookies.add(RedirectAttemptCookie.remove(oidcConfig, tenantId, originalUri).toString());
        return responseCookies;
    }

    // Package-private to allow focused tests to exercise subject construction without invoking remote OIDC flows.
    Subject buildSubject(Jwt jwt, SignedJwt signedJwt, Jwt idToken) {
        Principal principal = buildPrincipal(jwt, idToken);

        TokenCredential.Builder builder = TokenCredential.builder();
        jwt.issueTime().ifPresent(builder::issueTime);
        jwt.expirationTime().ifPresent(builder::expTime);
        jwt.issuer().ifPresent(builder::issuer);
        builder.token(signedJwt.tokenContent());
        builder.addToken(Jwt.class, jwt);
        builder.addToken(SignedJwt.class, signedJwt);

        Subject.Builder subjectBuilder = Subject.builder()
                .principal(principal)
                .addPublicCredential(TokenCredential.class, builder.build());

        if (useJwtGroups) {
            jwtGroups(jwt).forEach(group -> subjectBuilder.addGrant(Role.create(group)));
        }

        Optional<List<String>> scopes = jwt.scopes();
        scopes.ifPresent(scopeList -> scopeList.forEach(scope -> subjectBuilder.addGrant(Grant.builder()
                                                                                                 .name(scope)
                                                                                                 .type("scope")
                                                                                                 .build())));

        return subjectBuilder.build();

    }

    private List<String> jwtGroups(Jwt jwt) {
        if (OidcProvider.DEFAULT_JWT_GROUPS_PATH.equals(jwtGroupsPath)) {
            return jwt.userGroups().orElse(List.of());
        }
        return jwtGroupsClaim(jwt)
                .map(this::toGroups)
                .orElse(List.of());
    }

    private Optional<JsonValue> jwtGroupsClaim(Jwt jwt) {
        String[] pathSegments = jwtGroupsPath.split("/");
        Optional<JsonValue> currentValue = jwt.payloadClaimValue(pathSegments[0]);
        for (int i = 1; i < pathSegments.length; i++) {
            String pathSegment = pathSegments[i];
            currentValue = currentValue
                    .filter(it -> it instanceof JsonObject)
                    .flatMap(it -> it.asObject().value(pathSegment));
        }
        return currentValue;
    }

    private List<String> toGroups(JsonValue claimValue) {
        if (claimValue instanceof JsonArray groups) {
            return groups.values()
                    .stream()
                    .map(this::toGroup)
                    .toList();
        }
        String group = toGroup(claimValue);
        if (jwtGroupsSeparator == null) {
            return List.of(group);
        }
        return Stream.of(group.split(Pattern.quote(jwtGroupsSeparator)))
                .filter(it -> !it.isBlank())
                .toList();
    }

    private String toGroup(JsonValue groupValue) {
        if (groupValue instanceof JsonString group) {
            return group.value();
        }
        throw new JwtException("Invalid value. Expecting a string or string array for key " + jwtGroupsPath);
    }

    private Principal buildPrincipal(Jwt accessToken, Jwt idToken) {
        Jwt tokenToUse = idToken;
        if (idToken == null) {
            tokenToUse = accessToken;
        }

        String subject = tokenToUse.subject()
                .orElseThrow(() -> new JwtException("JWT does not contain subject claim, cannot create principal."));

        String name = tokenToUse.preferredUsername()
                .orElse(subject);

        Principal.Builder builder = Principal.builder();

        builder.name(name)
                .id(subject);

        tokenToUse.payloadClaimsJson()
                .forEach((key, jsonValue) -> builder.addAttribute(key, JwtUtil.toObject(jsonValue)));

        tokenToUse.email().ifPresent(value -> builder.addAttribute("email", value));
        tokenToUse.emailVerified().ifPresent(value -> builder.addAttribute("email_verified", value));
        tokenToUse.locale().ifPresent(value -> builder.addAttribute("locale", value));
        tokenToUse.familyName().ifPresent(value -> builder.addAttribute("family_name", value));
        tokenToUse.givenName().ifPresent(value -> builder.addAttribute("given_name", value));
        tokenToUse.fullName().ifPresent(value -> builder.addAttribute("full_name", value));

        return builder.build();
    }

    //Obtained from https://www.baeldung.com/java-random-string
    private static String generateRandomString() {
        int leftLimit = 48; // numeral '0'
        int rightLimit = 122; // letter 'z'
        int targetStringLength = 10;

        return RANDOM.get().ints(leftLimit, rightLimit + 1)
                .filter(i -> (i <= 57 || i >= 65) && (i <= 90 || i >= 97))
                .limit(targetStringLength)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    //Created based on https://datatracker.ietf.org/doc/html/rfc7636#section-4.1 -> see NOTE section
    private static String generateCodeVerifier() {
        byte[] randomBytes = new byte[32];
        RANDOM.get().nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

}
