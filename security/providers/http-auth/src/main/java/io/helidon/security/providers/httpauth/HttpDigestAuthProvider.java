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

package io.helidon.security.providers.httpauth;

import java.lang.System.Logger.Level;
import java.math.BigInteger;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;

import io.helidon.common.uri.UriInfo;
import io.helidon.config.Config;
import io.helidon.config.metadata.Configured;
import io.helidon.config.metadata.ConfiguredOption;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Principal;
import io.helidon.security.ProviderRequest;
import io.helidon.security.Role;
import io.helidon.security.SecurityEnvironment;
import io.helidon.security.SecurityResponse;
import io.helidon.security.Subject;
import io.helidon.security.SubjectType;
import io.helidon.security.spi.AuthenticationProvider;
import io.helidon.security.spi.SecurityProvider;

/**
 * Http authentication security provider.
 * Provides support for HTTP Digest username and password authentication, with support for role mapping.
 *
 * <p>
 * The Digest URI must match the raw {@link SecurityEnvironment#requestedPath()} and
 * {@link SecurityEnvironment#requestedQuery()}, including the raw query and path encoding.
 * For an origin-form target, an absolute Digest URI must match the externally requested origin discovered by the
 * integration, including any trusted proxy rewrite. Otherwise, the single Host header and request scheme determine the
 * origin. For an absolute-form target, the Digest URI must match the request's scheme and authority.
 * The raw path and query must match the recorded request target.
 * Schemes and hostnames are compared case-insensitively, and omitted HTTP or HTTPS ports use their respective defaults.
 * A mismatch fails authentication, or causes this provider to abstain when configured as optional.
 *
 * @deprecated HTTP Digest authentication relies on obsolete MD5-based authentication and will be removed in a future
 *             version without replacement
 */
@Deprecated(since = "4.5.0", forRemoval = true)
public final class HttpDigestAuthProvider implements AuthenticationProvider {
    static final String HEADER_AUTHENTICATION_REQUIRED = "WWW-Authenticate";
    static final String HEADER_AUTHENTICATION = "authorization";
    static final String DIGEST_PREFIX = "digest ";
    private static final int UNAUTHORIZED_STATUS_CODE = 401;
    private static final int SALT_LENGTH = 16;
    private static final int AES_NONCE_LENGTH = 12;
    private static final int NONCE_LENGTH = SALT_LENGTH + AES_NONCE_LENGTH + Long.BYTES
            + HttpAuthUtil.GCM_TAG_LENGTH / Byte.SIZE;
    private static final int MAX_ENCODED_NONCE_LENGTH = ((NONCE_LENGTH + 2) / 3) * 4;
    private static final String REQUESTED_ORIGIN = "io.helidon.security.requested-origin";
    private static final System.Logger LOGGER = System.getLogger(HttpDigestAuthProvider.class.getName());

    private final List<HttpDigest.Qop> digestQopOptions = new LinkedList<>();
    private final SecureUserStore userStore;
    private final boolean optional;
    private final String realm;
    private final SubjectType subjectType;
    private final HttpDigest.Algorithm digestAlgorithm;
    private final SecureRandom random;
    // Nonce validity - basically how often should we re-request authentication from the browser
    private final long digestNonceTimeoutMillis;
    // Derive the root key once; the default nonce format does not perform PBKDF2 per request.
    private final SecretKey nonceKey;
    private final char[] legacyNonceSecret;
    private final boolean legacyNonceEncryption;
    private final boolean legacyNonceFallback;

    private HttpDigestAuthProvider(Builder builder) {
        this.userStore = builder.userStore;
        this.optional = builder.optional;
        this.realm = builder.realm;
        this.subjectType = builder.subjectType;
        this.digestAlgorithm = builder.digestAlgorithm;
        this.digestQopOptions.addAll(builder.digestQopOptions);
        this.digestNonceTimeoutMillis = builder.digestNonceTimeoutMillis;
        this.nonceKey = HttpAuthUtil.nonceKey(builder.digestServerSecret);
        this.legacyNonceEncryption = builder.legacyNonceEncryption;
        this.legacyNonceFallback = builder.legacyNonceFallback;
        this.legacyNonceSecret = legacyNonceEncryption || legacyNonceFallback
                ? Arrays.copyOf(builder.digestServerSecret, builder.digestServerSecret.length)
                : null;

        this.random = new SecureRandom();
        if (legacyNonceEncryption || legacyNonceFallback) {
            LOGGER.log(Level.WARNING, "HTTP Digest legacy nonce compatibility can run PBKDF2 on unauthenticated requests. "
                    + "Disable it after the rolling upgrade.");
        }
    }

    /**
     * Get a builder instance to construct a new security provider.
     * Alternative approach is {@link #create(Config)} (or {@link HttpDigestAuthProvider#create(Config)}).
     *
     * @return builder to fluently construct Basic security provider
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Load this provider from configuration.
     *
     * @param config configuration
     * @return instance of provider configured from provided config
     * @deprecated use {@link #create(io.helidon.config.Config)} instead
     */
    @SuppressWarnings("removal")
    @Deprecated(since = "4.4.0", forRemoval = true)
    public static HttpDigestAuthProvider create(io.helidon.common.config.Config config) {
        return builder().config(config).build();
    }

    /**
     * Load this provider from configuration.
     *
     * @param config Configuration located at this provider's configuration (e.g. child is either http-basic-auth or
     *               http-digest-auth)
     * @return instance of provider configured from provided config
     */
    public static HttpDigestAuthProvider create(Config config) {
        return builder().config(config).build();
    }

    @Override
    public AuthenticationResponse authenticate(ProviderRequest providerRequest) {
        Map<String, List<String>> headers = providerRequest.env().headers();
        List<String> authorizationHeader = headers.get(HEADER_AUTHENTICATION);

        if (null == authorizationHeader) {
            return failOrAbstain("No " + HEADER_AUTHENTICATION + " header");
        }

        return authorizationHeader.stream()
                .filter(header -> header.toLowerCase().startsWith(DIGEST_PREFIX))
                .findFirst()
                .map(value -> validateDigestAuth(value, providerRequest.env()))
                .orElseGet(() -> failOrAbstain("Authorization header does not contain digest authentication"));

    }

    private static String nonce(long timeInMillis, Random random, SecretKey nonceKey, char[] legacyNonceSecret) {
        // Nonce contains a random salt, a random AES-GCM IV, and the encrypted timestamp with its tag.
        byte[] salt = new byte[SALT_LENGTH];
        random.nextBytes(salt);
        byte[] aesNonce = new byte[AES_NONCE_LENGTH];
        random.nextBytes(aesNonce);
        byte[] timestamp = HttpAuthUtil.toBytes(timeInMillis);

        Cipher cipher = legacyNonceSecret == null
                ? HttpAuthUtil.cipher(nonceKey, salt, aesNonce, Cipher.ENCRYPT_MODE)
                : HttpAuthUtil.legacyCipher(legacyNonceSecret, salt, aesNonce, Cipher.ENCRYPT_MODE);
        try {
            timestamp = cipher.doFinal(timestamp);

            byte[] result = new byte[salt.length + aesNonce.length + timestamp.length];
            System.arraycopy(salt, 0, result, 0, salt.length);
            System.arraycopy(aesNonce, 0, result, salt.length, aesNonce.length);
            System.arraycopy(timestamp, 0, result, aesNonce.length + salt.length, timestamp.length);

            return Base64.getEncoder().encodeToString(result);
        } catch (Exception e) {
            LOGGER.log(Level.ERROR, "Encryption failed, though this should not happen. This is a bug.", e);
            //returning an invalid nonce...
            return "failed_nonce_value";
        }
    }

    private static boolean matchesRequestTarget(String uri, SecurityEnvironment env) {
        URI targetUri = env.targetUri();
        if (targetUri != null && (targetUri.getRawFragment() != null
                || targetUri.isAbsolute() && (targetUri.getRawUserInfo() != null
                || targetUri.getRawAuthority() != null && targetUri.getRawAuthority().indexOf('@') >= 0))) {
            return false;
        }
        String path = env.requestedPath().rawPath();
        String requestTarget = (path.isEmpty() ? "/" : path)
                + env.requestedQuery().map(query -> "?" + query.rawValue()).orElse("");
        if ("*".equals(requestTarget)) {
            return "*".equals(uri);
        }
        if ("CONNECT".equals(env.requestedMethod())) {
            // CONNECT uses the literal host:port authority, not an absolute URI.
            return requestTarget.equals(uri);
        }

        try {
            if (requestTarget.startsWith("/")) {
                // Parsing the path with an explicit origin keeps a leading // in the path, not in the authority.
                if (URI.create("http://localhost" + requestTarget).getRawFragment() != null) {
                    return false;
                }
                if (uri.equals(requestTarget)) {
                    return true;
                }
            } else {
                URI absoluteTarget = URI.create(requestTarget);
                URI digestUri = URI.create(uri);
                return absoluteTarget.isAbsolute()
                        && authorityHost(absoluteTarget) != null
                        && absoluteTarget.getRawUserInfo() == null
                        && absoluteTarget.getRawFragment() == null
                        && digestUri.isAbsolute()
                        && authorityHost(digestUri) != null
                        && digestUri.getRawUserInfo() == null
                        && digestUri.getRawFragment() == null
                        && absoluteTarget.getScheme().equalsIgnoreCase(digestUri.getScheme())
                        && matchesAuthority(digestUri, absoluteTarget.getScheme(), absoluteTarget.getRawAuthority())
                        && pathAndQuery(absoluteTarget).equals(pathAndQuery(digestUri));
            }

            URI digestUri = URI.create(uri);
            if (!digestUri.isAbsolute() || authorityHost(digestUri) == null
                    || digestUri.getRawUserInfo() != null || digestUri.getRawFragment() != null) {
                return false;
            }

            List<String> hostHeaders = env.headers().get("host");
            if (hostHeaders != null && (hostHeaders.size() != 1 || hostHeaders.get(0).isEmpty())) {
                return false;
            }
            String authority;
            String scheme;
            Object discoveredOrigin = env.abacAttributeRaw(REQUESTED_ORIGIN);
            if (discoveredOrigin != null) {
                if (!(discoveredOrigin instanceof String originValue)) {
                    return false;
                }
                URI requestedOrigin = URI.create(originValue);
                if (authorityHost(requestedOrigin) == null || requestedOrigin.getRawUserInfo() != null
                        || !requestedOrigin.getRawPath().isEmpty() || requestedOrigin.getRawQuery() != null
                        || requestedOrigin.getRawFragment() != null) {
                    return false;
                }
                authority = requestedOrigin.getRawAuthority();
                scheme = requestedOrigin.getScheme();
            } else {
                if (hostHeaders == null) {
                    if (targetUri == null || !targetUri.isAbsolute()) {
                        return false;
                    }
                    authority = targetUri.getRawAuthority();
                } else {
                    authority = hostHeaders.get(0);
                }
                scheme = targetUri == null || targetUri.getScheme() == null ? env.transport() : targetUri.getScheme();
            }
            if (scheme == null || authority == null || authority.isEmpty()
                    || !scheme.equalsIgnoreCase(digestUri.getScheme())
                    || !matchesAuthority(digestUri, scheme, authority)) {
                return false;
            }
            return pathAndQuery(digestUri).equals(requestTarget);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String pathAndQuery(URI uri) {
        String rawPath = uri.getRawPath();
        String path = rawPath == null || rawPath.isEmpty() ? "/" : rawPath;
        String rawQuery = uri.getRawQuery();
        return rawQuery == null ? path : path + "?" + rawQuery;
    }

    private static boolean matchesAuthority(URI digestUri, String scheme, String authority) {
        URI requestOrigin = URI.create(scheme + "://" + authority);
        String host = authorityHost(requestOrigin);
        if (host == null
                || requestOrigin.getRawUserInfo() != null
                || !requestOrigin.getRawPath().isEmpty()
                || requestOrigin.getRawQuery() != null
                || requestOrigin.getRawFragment() != null) {
            return false;
        }
        String digestHost = authorityHost(digestUri);
        int zone = host.startsWith("[") ? host.indexOf('%') : -1;
        return digestHost != null && host.equalsIgnoreCase(digestHost)
                // Do not case-fold an IPv6 zone identifier.
                && (zone < 0 || host.regionMatches(zone, digestHost, zone, host.length() - zone))
                && effectivePort(requestOrigin) == effectivePort(digestUri);
    }

    private static String authorityHost(URI uri) {
        String authority = uri.getRawAuthority();
        if (authority == null || authority.isEmpty() || authority.indexOf('@') >= 0) {
            return null;
        }
        String host = uri.getHost();
        if (host != null) {
            return host;
        }
        int colon = authority.lastIndexOf(':');
        String registeredName = colon < 0 ? authority : authority.substring(0, colon);
        if (registeredName.isEmpty() || registeredName.indexOf(':') >= 0
                || registeredName.indexOf('[') >= 0 || registeredName.indexOf(']') >= 0) {
            return null;
        }
        return UriInfo.builder().authority(authority).build().host();
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        if (uri.getHost() == null) {
            String authority = uri.getRawAuthority();
            int colon = authority.lastIndexOf(':');
            if (colon > authority.lastIndexOf(']') && colon < authority.length() - 1) {
                for (int i = colon + 1; i < authority.length(); i++) {
                    char digit = authority.charAt(i);
                    if (digit < '0' || digit > '9') {
                        throw new IllegalArgumentException("Invalid authority port");
                    }
                }
                return Integer.parseInt(authority.substring(colon + 1));
            }
        }
        if ("http".equalsIgnoreCase(uri.getScheme())) {
            return 80;
        }
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            return 443;
        }
        return -1;
    }

    private AuthenticationResponse validateDigestAuth(String headerValue, SecurityEnvironment env) {
        DigestToken token;
        try {
            token = DigestToken.fromAuthorizationHeader(headerValue.substring(DIGEST_PREFIX.length()),
                                                        env.method().toLowerCase());
        } catch (HttpAuthException e) {
            LOGGER.log(Level.TRACE, "Failed to process digest token", e);
            return failOrAbstain(e.getMessage());
        }
        if (!matchesRequestTarget(token.getUri(), env)) {
            return failOrAbstain("Digest URI does not match request target");
        }
        if (token.getNonce().length() > MAX_ENCODED_NONCE_LENGTH) {
            return failOrAbstain("Invalid nonce length");
        }

        // decrypt
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(token.getNonce());
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.TRACE, "Failed to base64 decode nonce", e);
            // not base 64
            return failOrAbstain("Nonce must be base64 encoded");
        }
        if (bytes.length != NONCE_LENGTH) {
            return failOrAbstain("Invalid nonce length");
        }
        byte[] salt = new byte[SALT_LENGTH];
        byte[] aesNonce = new byte[AES_NONCE_LENGTH];
        byte[] encryptedBytes = new byte[bytes.length - SALT_LENGTH - AES_NONCE_LENGTH];

        System.arraycopy(bytes, 0, salt, 0, salt.length);
        System.arraycopy(bytes, SALT_LENGTH, aesNonce, 0, aesNonce.length);
        System.arraycopy(bytes, SALT_LENGTH + AES_NONCE_LENGTH, encryptedBytes, 0, encryptedBytes.length);
        long nonceTimestamp;
        try {
            nonceTimestamp = decryptNonceTimestamp(salt, aesNonce, encryptedBytes, legacyNonceEncryption);
        } catch (Exception e) {
            if (!legacyNonceFallback) {
                LOGGER.log(Level.TRACE, "Failed to validate nonce", e);
                return failOrAbstain("Invalid nonce value");
            }
            try {
                nonceTimestamp = decryptNonceTimestamp(salt, aesNonce, encryptedBytes, !legacyNonceEncryption);
            } catch (Exception fallbackException) {
                e.addSuppressed(fallbackException);
                LOGGER.log(Level.TRACE, "Failed to validate nonce", e);
                return failOrAbstain("Invalid nonce value");
            }
        }
        if ((System.currentTimeMillis() - nonceTimestamp) > digestNonceTimeoutMillis) {
            return failOrAbstain("Nonce timeout");
        }

        // validate realm
        if (!realm.equals(token.getRealm())) {
            if (LOGGER.isLoggable(Level.TRACE)) {
                LOGGER.log(Level.TRACE, "Invalid realm. Expected " + realm + ", got: " + token.getRealm());
            }
            return failOrAbstain("Invalid realm");
        }

        return userStore.user(token.getUsername())
                .map(user -> {
                    if (token.validateLogin(user)) {
                        // yay, correct user and password!!!
                        if (subjectType == SubjectType.USER) {
                            return AuthenticationResponse.success(buildSubject(user));
                        } else {
                            return AuthenticationResponse.successService(buildSubject(user));
                        }
                    } else {
                        return failOrAbstain("Invalid username or password");
                    }
                })
                .orElseGet(() -> failOrAbstain("Invalid username or password"));
    }

    private long decryptNonceTimestamp(byte[] salt, byte[] aesNonce, byte[] encryptedBytes, boolean legacy) {
        Cipher cipher = legacy
                ? HttpAuthUtil.legacyCipher(legacyNonceSecret, salt, aesNonce, Cipher.DECRYPT_MODE)
                : HttpAuthUtil.cipher(nonceKey, salt, aesNonce, Cipher.DECRYPT_MODE);
        try {
            byte[] timestampBytes = cipher.doFinal(encryptedBytes);
            return HttpAuthUtil.toLong(timestampBytes, 0, timestampBytes.length);
        } catch (GeneralSecurityException e) {
            throw new HttpAuthException("Failed to decrypt nonce", e);
        }
    }

    private AuthenticationResponse failOrAbstain(String message) {
        if (optional) {
            return AuthenticationResponse.builder()
                    .status(SecurityResponse.SecurityStatus.ABSTAIN)
                    .description(message)
                    .build();
        } else {
            return AuthenticationResponse.builder()
                    .statusCode(UNAUTHORIZED_STATUS_CODE)
                    .responseHeader(HEADER_AUTHENTICATION_REQUIRED, buildChallenge())
                    .status(AuthenticationResponse.SecurityStatus.FAILURE)
                    .description(message)
                    .build();
        }
    }

    private String buildChallenge() {
        StringBuilder challenge = new StringBuilder();
        challenge.append("Digest realm=\"").append(realm).append("\"");

        //challenge for digest
        if (!digestQopOptions.isEmpty()) {
            challenge.append(", qop=\"").append(join(digestQopOptions)).append("\"");
        }
        challenge.append(", algorithm=\"").append(digestAlgorithm.getAlgorithm()).append("\"");
        challenge.append(", nonce=\"")
                .append(nonce(System.currentTimeMillis(), random, nonceKey,
                              legacyNonceEncryption ? legacyNonceSecret : null))
                .append("\"");
        challenge.append(", opaque=\"").append(opaque()).append("\"");

        String challengeString = challenge.toString();

        if (LOGGER.isLoggable(Level.TRACE)) {
            LOGGER.log(Level.TRACE, "Sending challenge: {0}", challengeString);
        }

        return challengeString;
    }

    private String opaque() {
        //opaque is now just a random string
        //todo we may provide this as builder option, to allow user to supply their opaque (we should provide them request)
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private String join(List<HttpDigest.Qop> digestQopOptions) {
        return digestQopOptions.stream().map(HttpDigest.Qop::getQop).collect(Collectors.joining(","));
    }

    private Subject buildSubject(SecureUserStore.User user) {
        Subject.Builder builder = Subject.builder()
                .principal(Principal.builder()
                                   .name(user.login())
                                   .build())
                .addPrivateCredential(SecureUserStore.User.class, user);

        user.roles()
                .forEach(role -> builder.addGrant(Role.create(role)));

        return builder.build();
    }

    /**
     * {@link HttpDigestAuthProvider} fluent API builder.
     *
     * @deprecated HTTP Digest authentication relies on obsolete MD5-based authentication and will be removed in a
     *             future version without replacement
     */
    @Configured(prefix = HttpDigestAuthService.PROVIDER_CONFIG_KEY,
                description = "Http digest authentication security provider",
                provides = {SecurityProvider.class, AuthenticationProvider.class})
    @Deprecated(since = "4.5.0", forRemoval = true)
    public static final class Builder implements io.helidon.common.Builder<Builder, HttpDigestAuthProvider> {

        private static final String DEFAULT_REALM = "Helidon";
        private static final SecureUserStore EMPTY_STORE = login -> Optional.empty();
        /**
         * Default is 24 hours.
         */
        public static final long DEFAULT_DIGEST_NONCE_TIMEOUT = 24 * 60 * 60 * 1000;
        private final List<HttpDigest.Qop> digestQopOptions = new LinkedList<>();
        private SecureUserStore userStore = EMPTY_STORE;
        private boolean optional = false;
        private String realm = DEFAULT_REALM;
        private SubjectType subjectType = SubjectType.USER;
        private HttpDigest.Algorithm digestAlgorithm = HttpDigest.Algorithm.MD5;
        private boolean noDigestQop = false;
        private long digestNonceTimeoutMillis = DEFAULT_DIGEST_NONCE_TIMEOUT;
        private char[] digestServerSecret;
        private boolean legacyNonceEncryption;
        private boolean legacyNonceFallback;

        private Builder() {
        }

        /**
         * Update builder from configuration.
         *
         * @param config to read configuration from, located on the node of the provider
         * @return updated builder instance
         * @deprecated use {@link #config(io.helidon.config.Config)} instead
         */
        @SuppressWarnings("removal")
        @Deprecated(since = "4.4.0", forRemoval = true)
        public Builder config(io.helidon.common.config.Config config) {
            return config(Config.config(config));
        }

        /**
         * Update builder from configuration.
         *
         * @param config to read configuration from, located on the node of the provider
         * @return updated builder instance
         */
        public Builder config(Config config) {
            config.get("optional").asBoolean().ifPresent(this::optional);
            config.get("realm").asString().ifPresent(this::realm);
            config.get("users").as(ConfigUserStore::create).ifPresent(this::userStore);
            config.get("algorithm").asString().as(HttpDigest.Algorithm::valueOf).ifPresent(this::digestAlgorithm);
            config.get("nonce-timeout-millis").asLong()
                    .ifPresent(timeout -> this.digestNonceTimeout(timeout, TimeUnit.MILLISECONDS));
            config.get("principal-type").asString().as(SubjectType::valueOf).ifPresent(this::subjectType);

            config.get("server-secret")
                    .asString()
                    .map(String::toCharArray)
                    .ifPresent(this::digestServerSecret);
            config.get("legacy-nonce-encryption").asBoolean().ifPresent(this::legacyNonceEncryption);
            config.get("legacy-nonce-fallback").asBoolean().ifPresent(this::legacyNonceFallback);

            config.get("qop").asList(HttpDigest.Qop::create).ifPresent(qop -> {
                if (qop.isEmpty()) {
                    noDigestQop();
                } else {
                    qop.forEach(this::addDigestQop);
                }
            });

            return this;
        }

        private static char[] randomSecret() {
            SecureRandom random = new SecureRandom();
            String pwd = new BigInteger(130, random).toString(32);

            return pwd.toCharArray();
        }

        @Override
        public HttpDigestAuthProvider build() {
            if (digestQopOptions.isEmpty() && !noDigestQop) {
                digestQopOptions.add(HttpDigest.Qop.AUTH);
            }

            Objects.requireNonNull(userStore, "User store must be configured");
            if (digestServerSecret == null) {
                digestServerSecret = randomSecret();
            }

            return new HttpDigestAuthProvider(this);
        }

        /**
         * Principal type this provider extracts (and also propagates).
         *
         * @param subjectType type of principal
         * @return updated builder instance
         */
        @ConfiguredOption(key = "principal-type", value = "USER")
        public Builder subjectType(SubjectType subjectType) {
            this.subjectType = subjectType;

            switch (subjectType) {
            case USER:
            case SERVICE:
                break;
            default:
                throw new SecurityException("Invalid configuration. Principal type not supported: " + subjectType);
            }

            return this;
        }

        /**
         * Set user store to obtain passwords and roles based on logins.
         *
         * @param store User store to use
         * @return updated builder instance
         */
        @ConfiguredOption(key = "users", type = ConfigUserStore.ConfigUser.class, kind = ConfiguredOption.Kind.LIST)
        public Builder userStore(SecureUserStore store) {
            this.userStore = store;
            return this;
        }

        /**
         * Whether authentication is required.
         * By default, request will fail if the authentication cannot be verified.
         * If set to true, this provider will abstain when authentication cannot be verified.
         *
         * @param optional whether authentication is optional (true) or required (false)
         * @return updated builder instance
         */
        @ConfiguredOption("false")
        public Builder optional(boolean optional) {
            this.optional = optional;
            return this;
        }

        /**
         * Set the realm to use when challenging users.
         *
         * @param realm security realm name to send to browser (or any other client) when unauthenticated
         * @return updated builder instance
         */
        @ConfiguredOption(DEFAULT_REALM)
        public Builder realm(String realm) {
            this.realm = realm;
            return this;
        }

        /**
         * Digest algorithm to use.
         *
         * @param algorithm Algorithm to use, default is {@link HttpDigest.Algorithm#MD5}
         * @return updated builder instance
         */
        @ConfiguredOption(key = "algorithm", value = "MD5")
        public Builder digestAlgorithm(HttpDigest.Algorithm algorithm) {
            this.digestAlgorithm = algorithm;
            return this;
        }

        /**
         * How long will the nonce value be valid. When timed-out, browser will re-request username/password.
         * Defaults to {@link #DEFAULT_DIGEST_NONCE_TIMEOUT} {@link TimeUnit#MILLISECONDS}.
         *
         * @param duration Duration value
         * @param unit     Duration time unit
         * @return updated builder instance
         */
        @ConfiguredOption(key = "nonce-timeout-millis",
                          type = Long.class,
                          value = "86400000",
                          description = "How long will the nonce value be valid. When timed-out, "
                                  + "browser will re-request username/password.")
        public Builder digestNonceTimeout(long duration, TimeUnit unit) {
            this.digestNonceTimeoutMillis = unit.toMillis(duration);
            return this;
        }

        /**
         * The nonce is encrypted using this secret - to make sure the nonce we get back was generated by us and to
         * make sure we can safely time-out nonce values.
         * PBKDF2 derives a nonce root key once when the provider is built. Individual nonce encryption keys are
         * derived from that root key and a fresh salt using HMAC-SHA256.
         * This secret must be the same for all service instances (or all services that want to share the same authentication).
         * Defaults to a random password - e.g. if deployed to multiple servers, the authentication WILL NOT WORK. You MUST
         * provide your own password to work in a distributed environment with non-sticky load balancing.
         * By default, legacy per-nonce PBKDF2 nonces require a fresh challenge. During a rolling upgrade, the
         * temporary {@link #legacyNonceEncryption(boolean)} and {@link #legacyNonceFallback(boolean)} options
         * allow both nonce formats to coexist at the cost of unauthenticated PBKDF2 work.
         *
         * @param serverSecret a password to encrypt our nonce values with
         * @return updated builder instance
         */
        @ConfiguredOption(key = "server-secret", type = String.class)
        public Builder digestServerSecret(char[] serverSecret) {
            this.digestServerSecret = Arrays.copyOf(serverSecret, serverSecret.length);

            return this;
        }

        /**
         * Write and validate legacy per-nonce PBKDF2 nonces so older nodes can read challenges from upgraded nodes.
         * When disabled, new challenges use the fast nonce format. If enabled, each legacy challenge and validation
         * of a correctly sized nonce runs PBKDF2; this is a temporary rolling-upgrade option, not a steady-state setting.
         * Defaults to {@code false}.
         *
         * @param legacyNonceEncryption whether to issue legacy Digest challenges
         * @return updated builder instance
         */
        @ConfiguredOption("false")
        public Builder legacyNonceEncryption(boolean legacyNonceEncryption) {
            this.legacyNonceEncryption = legacyNonceEncryption;
            return this;
        }

        /**
         * Retry nonce validation with the alternate format after primary validation fails.
         * If {@link #legacyNonceEncryption(boolean)} is disabled, this accepts legacy nonces; otherwise it accepts
         * fast-format nonces as well. An unauthenticated client can trigger PBKDF2 by sending a malformed nonce of
         * the expected length while this option is enabled. Disable it after legacy challenges expire.
         * Defaults to {@code false}.
         *
         * @param legacyNonceFallback whether to retry with the alternate nonce format
         * @return updated builder instance
         */
        @ConfiguredOption("false")
        public Builder legacyNonceFallback(boolean legacyNonceFallback) {
            this.legacyNonceFallback = legacyNonceFallback;
            return this;
        }

        /**
         * Digest QOP to support.
         *
         * @param qop qop to add to list of supported qops
         * @return updated builder instance
         */
        @ConfiguredOption(key = "qop",
                          value = "NONE",
                          description = "Only `AUTH` supported. If left empty,"
                                  + " uses the legacy approach (older RFC version). `AUTH-INT` is not supported.")
        public Builder addDigestQop(HttpDigest.Qop qop) {
            this.digestQopOptions.add(qop);
            return this;
        }

        /**
         * Do not use qop in challenge (will fallback to legacy RFC-2069 instead of RFC-2617.
         *
         * @return updated builder instance
         */
        public Builder noDigestQop() {
            this.noDigestQop = true;
            this.digestQopOptions.clear();
            return this;
        }
    }
}
