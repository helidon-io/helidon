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

package io.helidon.security.providers.httpauth;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.MessageDigestSpi;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityResponse;

import org.hamcrest.CustomTypeSafeMatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

@Isolated("Counts process-wide SHA-256 work through a temporary JCA provider")
class HttpDigestNonceTest {
    private static final String PBKDF2 = "PBKDF2WithHmacSHA256";
    private static final String SHA_256 = "SHA-256";
    private static final int NON_PBKDF2_HASH_ALLOWANCE = 16;
    private static final String COUNTING_PROVIDER = "HttpDigestNonceTest-SHA256";
    private static final String SERVER_SECRET = "test-server-secret";
    private static final AtomicInteger HASH_OPERATIONS = new AtomicInteger();

    private static Provider delegateProvider;
    private static int pbkdf2HashOperations;

    @BeforeAll
    static void installCountingProvider() throws GeneralSecurityException {
        delegateProvider = MessageDigest.getInstance(SHA_256).getProvider();
        PBEKeySpec keySpec = new PBEKeySpec(SERVER_SECRET.toCharArray(), new byte[16], 10_000, 256);
        try {
            byte[] expected = SecretKeyFactory.getInstance(PBKDF2).generateSecret(keySpec).getEncoded();
            assertThat(java.security.Security.getProvider(COUNTING_PROVIDER), nullValue());
            assertThat(java.security.Security.insertProviderAt(new CountingProvider(), 1), is(1));

            // MessageDigest providers do not require JCE signing. Observe real work in the JDK's PBKDF2 implementation.
            HASH_OPERATIONS.set(0);
            byte[] actual = SecretKeyFactory.getInstance(PBKDF2).generateSecret(keySpec).getEncoded();
            assertThat(actual, is(expected));
            pbkdf2HashOperations = HASH_OPERATIONS.get();
            assertThat(pbkdf2HashOperations, new CustomTypeSafeMatcher<Integer>("at least 10,000 SHA-256 operations") {
                @Override
                protected boolean matchesSafely(Integer value) {
                    return value >= 10_000;
                }
            });
        } finally {
            keySpec.clearPassword();
        }
    }

    @AfterAll
    static void removeCountingProvider() {
        java.security.Security.removeProvider(COUNTING_PROVIDER);
    }

    @Test
    void providerConstructionDerivesNonceKeyOnce() {
        HASH_OPERATIONS.set(0);
        security(SERVER_SECRET, false);
        assertPbkdf2Work(1);
    }

    @Test
    void challengeDoesNotRunPbkdf2() {
        Security security = security(SERVER_SECRET, false);
        HASH_OPERATIONS.set(0);

        AuthenticationResponse response = authenticate(security);

        assertChallenge(response);
        assertPbkdf2Work(0);
    }

    @Test
    void forgedNonceDoesNotRunPbkdf2() {
        Security security = security(SERVER_SECRET, false);
        HASH_OPERATIONS.set(0);

        AuthenticationResponse response = authenticate(security, encodedNonce(52));

        assertChallenge(response);
        assertPbkdf2Work(0);
    }

    @Test
    void validNonceDoesNotRunPbkdf2() {
        Security security = security(SERVER_SECRET, false);
        String nonce = challengeNonce(authenticate(security));
        HASH_OPERATIONS.set(0);

        AuthenticationResponse response = authenticate(security, nonce);

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        assertPbkdf2Work(0);
    }

    @Test
    void optionalProviderDoesNotRunPbkdf2ForForgedNonce() {
        Security security = security(SERVER_SECRET, true);
        HASH_OPERATIONS.set(0);

        AuthenticationResponse response = authenticate(security, encodedNonce(52));

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.ABSTAIN));
        assertPbkdf2Work(0);
    }

    @Test
    void providersSharingSecretAcceptEachOthersNonces() {
        Security first = security(SERVER_SECRET, false);
        Security second = security(SERVER_SECRET, false);
        String nonce = challengeNonce(authenticate(first));

        assertThat(authenticate(second, nonce).status(), is(SecurityResponse.SecurityStatus.SUCCESS));
    }

    @Test
    void differentSecretsRejectNonces() {
        Security first = security(SERVER_SECRET, false);
        Security second = security("another-server-secret", false);
        String nonce = challengeNonce(authenticate(first));

        assertChallenge(authenticate(second, nonce));
    }

    @Test
    void challengeNoncesAreDistinct() {
        Security security = security(SERVER_SECRET, false);

        assertThat(challengeNonce(authenticate(security)), not(challengeNonce(authenticate(security))));
    }

    @Test
    void malformedNoncesAreChallengedWithoutPbkdf2() {
        Security security = security(SERVER_SECRET, false);
        List<String> nonces = List.of(encodedNonce(0),
                                     encodedNonce(16),
                                     encodedNonce(17),
                                     encodedNonce(27),
                                     encodedNonce(28),
                                     encodedNonce(51),
                                     encodedNonce(53),
                                     encodedNonce(1024),
                                     "%".repeat(72));
        for (String nonce : nonces) {
            HASH_OPERATIONS.set(0);
            assertChallenge(authenticate(security, nonce));
            assertPbkdf2Work(0);
        }
    }

    @Test
    void tamperedNoncesAreRejected() {
        Security security = security(SERVER_SECRET, false);
        byte[] nonce = Base64.getDecoder().decode(challengeNonce(authenticate(security)));
        for (int index : List.of(0, 16, 28, nonce.length - 1)) {
            byte[] tampered = Arrays.copyOf(nonce, nonce.length);
            tampered[index] ^= 1;
            assertChallenge(authenticate(security, Base64.getEncoder().encodeToString(tampered)));
        }
    }

    @Test
    void legacyNonceIsChallengedWithoutPbkdf2() throws Exception {
        Security security = security(SERVER_SECRET, false);
        String nonce = legacyNonce();
        HASH_OPERATIONS.set(0);

        AuthenticationResponse response = authenticate(security, nonce);

        assertChallenge(response);
        assertPbkdf2Work(0);
        assertThat(authenticate(security, challengeNonce(response)).status(),
                   is(SecurityResponse.SecurityStatus.SUCCESS));
    }

    @Test
    void legacyWriterProducesNoncesOlderNodesCanRead() throws Exception {
        Security legacyWriter = security(SERVER_SECRET, false, true, false);
        String issuedByOldNode = legacyNonce();
        HASH_OPERATIONS.set(0);

        long beforeChallenge = System.currentTimeMillis();
        String issuedByNewNode = challengeNonce(authenticate(legacyWriter));

        assertPbkdf2Work(1);
        long issuedAt = decryptLegacyNonce(issuedByNewNode);
        long afterChallenge = System.currentTimeMillis();
        assertThat(issuedAt, new CustomTypeSafeMatcher<Long>("a nonce timestamp between "
                                                                   + beforeChallenge + " and " + afterChallenge) {
            @Override
            protected boolean matchesSafely(Long value) {
                return value >= beforeChallenge && value <= afterChallenge;
            }
        });

        HASH_OPERATIONS.set(0);
        assertThat(authenticate(legacyWriter, issuedByOldNode).status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        assertPbkdf2Work(1);

        HASH_OPERATIONS.set(0);
        assertThat(authenticate(legacyWriter, issuedByNewNode).status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        assertPbkdf2Work(1);
    }

    @Test
    void fastWriterCanReadLegacyNoncesWithFallback() throws Exception {
        String oldNonce = legacyNonce();
        Security fallback = security(SERVER_SECRET, false, false, true);
        HASH_OPERATIONS.set(0);

        assertThat(authenticate(fallback, oldNonce).status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        assertPbkdf2Work(1);

        String fastNonce = challengeNonce(authenticate(fallback));
        HASH_OPERATIONS.set(0);
        assertThat(authenticate(fallback, fastNonce).status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        assertPbkdf2Work(0);
    }

    @Test
    void legacyWriterReadsFastNoncesOnlyWithFallback() {
        Security fastWriter = security(SERVER_SECRET, false);
        String fastNonce = challengeNonce(authenticate(fastWriter));
        Security legacyOnly = security(SERVER_SECRET, false, true, false);
        Security legacyFallback = security(SERVER_SECRET, false, true, true);
        HASH_OPERATIONS.set(0);

        assertChallenge(authenticate(legacyOnly, fastNonce));
        assertPbkdf2Work(2);

        HASH_OPERATIONS.set(0);
        assertThat(authenticate(legacyFallback, fastNonce).status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        assertPbkdf2Work(1);
    }

    @Test
    void fallbackExposesLegacyWorkOnlyForCorrectlySizedNonces() {
        Security fallback = security(SERVER_SECRET, false, false, true);
        HASH_OPERATIONS.set(0);

        assertChallenge(authenticate(fallback, encodedNonce(27)));
        assertPbkdf2Work(0);

        assertChallenge(authenticate(fallback, encodedNonce(52)));
        assertPbkdf2Work(1);
    }

    @Test
    void configEnablesBothLegacyRolloutOptions() {
        Config config = Config.create(ConfigSources.create(Map.of("realm", "test",
                                                                "server-secret", SERVER_SECRET,
                                                                "legacy-nonce-encryption", "true",
                                                                "legacy-nonce-fallback", "true")));
        HttpDigestAuthProvider provider = HttpDigestAuthProvider.builder()
                .config(config)
                .userStore(userStore())
                .build();
        Security configured = Security.builder().addAuthenticationProvider(provider, "digest").build();
        Security fastWriter = security(SERVER_SECRET, false);
        String fastNonce = challengeNonce(authenticate(fastWriter));

        assertThat(authenticate(configured, fastNonce).status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        String legacyNonce = challengeNonce(authenticate(configured));
        assertThat(authenticate(configured, legacyNonce).status(), is(SecurityResponse.SecurityStatus.SUCCESS));
        assertChallenge(authenticate(fastWriter, legacyNonce));
    }

    @Test
    void expiredLegacyNonceStillExpiresWithFallback() throws Exception {
        Security fallback = security(SERVER_SECRET, false, false, true);
        String expired = legacyNonce(System.currentTimeMillis()
                                             - HttpDigestAuthProvider.Builder.DEFAULT_DIGEST_NONCE_TIMEOUT - 1000);

        AuthenticationResponse response = authenticate(fallback, expired);

        assertChallenge(response);
        assertThat(response.description().orElse(""), is("Nonce timeout"));
    }

    @Test
    void fallbackRejectsNoncesFromDifferentServerSecrets() throws Exception {
        Security fallback = security("another-server-secret", false, false, true);
        Security writer = security(SERVER_SECRET, false);
        String fastNonce = challengeNonce(authenticate(writer));
        String oldNonce = legacyNonce();

        assertChallenge(authenticate(fallback, fastNonce));
        assertChallenge(authenticate(fallback, oldNonce));
    }

    @Test
    void optionalProviderAbstainsWithoutChallengeForLegacyNonce() throws Exception {
        Security optional = security(SERVER_SECRET, true);
        String nonce = legacyNonce();
        HASH_OPERATIONS.set(0);

        AuthenticationResponse response = authenticate(optional, nonce);

        assertThat(response.status(), is(SecurityResponse.SecurityStatus.ABSTAIN));
        assertThat(response.responseHeaders().keySet(), not(hasItem("WWW-Authenticate")));
        assertPbkdf2Work(0);
    }

    private static void assertPbkdf2Work(int expectedDerivations) {
        int minimum = expectedDerivations * pbkdf2HashOperations;
        // Fast nonce HMACs also use SHA-256, but do not perform thousands of iterations.
        int maximum = minimum + NON_PBKDF2_HASH_ALLOWANCE;
        assertThat(HASH_OPERATIONS.get(), new CustomTypeSafeMatcher<Integer>("SHA-256 operations in ["
                                                                                    + minimum + ", " + maximum + "]") {
            @Override
            protected boolean matchesSafely(Integer value) {
                return value >= minimum && value <= maximum;
            }
        });
    }

    private static Security security(String serverSecret, boolean optional) {
        return security(serverSecret, optional, false, false);
    }

    private static Security security(String serverSecret, boolean optional,
                                     boolean legacyNonceEncryption, boolean legacyNonceFallback) {
        HttpDigestAuthProvider provider = HttpDigestAuthProvider.builder()
                .realm("test")
                .digestServerSecret(serverSecret.toCharArray())
                .optional(optional)
                .legacyNonceEncryption(legacyNonceEncryption)
                .legacyNonceFallback(legacyNonceFallback)
                .userStore(userStore())
                .build();
        return Security.builder().addAuthenticationProvider(provider, "digest").build();
    }

    private static SecureUserStore userStore() {
        return login -> "jack".equals(login)
                ? Optional.of(new TestUser("jack", "jackIsGreat".toCharArray(), Set.of("user")))
                : Optional.empty();
    }

    private static AuthenticationResponse authenticate(Security security) {
        return security.contextBuilder("digest-nonce").build()
                .atnClientBuilder().explicitProvider("digest").buildAndGet();
    }

    private static AuthenticationResponse authenticate(Security security, String nonce) {
        SecurityContext context = security.contextBuilder("digest-nonce").build();
        context.env(context.env().derive()
                            .method("GET")
                            .path("/digest")
                            .header("authorization", authorization(nonce))
                            .build());
        return context.atnClientBuilder().explicitProvider("digest").buildAndGet();
    }

    private static void assertChallenge(AuthenticationResponse response) {
        assertThat(response.status(), is(SecurityResponse.SecurityStatus.FAILURE));
        assertThat(response.statusCode().orElse(0), is(401));
        assertThat(response.responseHeaders().keySet(), hasItem("WWW-Authenticate"));
    }

    private static String challengeNonce(AuthenticationResponse response) {
        assertChallenge(response);
        String challenge = response.responseHeaders().get("WWW-Authenticate").get(0);
        String prefix = "nonce=\"";
        int start = challenge.indexOf(prefix) + prefix.length();
        return challenge.substring(start, challenge.indexOf('"', start));
    }

    private static String authorization(String nonce) {
        DigestToken token = new DigestToken();
        token.setAlgorithm(HttpDigest.Algorithm.MD5);
        token.setQop(HttpDigest.Qop.AUTH);
        token.setUsername("jack");
        token.setRealm("test");
        token.setUri("/digest");
        token.setMethod("GET");
        token.setNonce(nonce);
        token.setOpaque("opaque");
        token.setNc("00000001");
        token.setCnonce("client-nonce");
        return "Digest username=\"jack\", realm=\"test\", nonce=\"" + nonce + "\", uri=\"/digest\", "
                + "algorithm=MD5, response=\"" + token.digest("jackIsGreat".toCharArray()) + "\", "
                + "opaque=\"opaque\", qop=auth, nc=00000001, cnonce=\"client-nonce\"";
    }

    private static String encodedNonce(int size) {
        byte[] bytes = new byte[size];
        Arrays.fill(bytes, (byte) 1);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static String legacyNonce() throws Exception {
        return legacyNonce(System.currentTimeMillis());
    }

    private static String legacyNonce(long timestampMillis) throws Exception {
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[16];
        byte[] iv = new byte[12];
        random.nextBytes(salt);
        random.nextBytes(iv);
        PBEKeySpec keySpec = new PBEKeySpec(SERVER_SECRET.toCharArray(), salt, 10000, 256);
        try {
            SecretKey key = SecretKeyFactory.getInstance(PBKDF2).generateSecret(keySpec);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key.getEncoded(), "AES"), new GCMParameterSpec(128, iv));
            byte[] timestamp = ByteBuffer.allocate(Long.BYTES).putLong(timestampMillis).array();
            byte[] encrypted = cipher.doFinal(timestamp);
            byte[] nonce = ByteBuffer.allocate(salt.length + iv.length + encrypted.length)
                    .put(salt).put(iv).put(encrypted).array();
            return Base64.getEncoder().encodeToString(nonce);
        } finally {
            keySpec.clearPassword();
        }
    }

    private static long decryptLegacyNonce(String nonce) throws Exception {
        byte[] bytes = Base64.getDecoder().decode(nonce);
        byte[] salt = Arrays.copyOfRange(bytes, 0, 16);
        byte[] iv = Arrays.copyOfRange(bytes, 16, 28);
        byte[] encrypted = Arrays.copyOfRange(bytes, 28, bytes.length);
        PBEKeySpec keySpec = new PBEKeySpec(SERVER_SECRET.toCharArray(), salt, 10000, 256);
        try {
            SecretKey key = SecretKeyFactory.getInstance(PBKDF2).generateSecret(keySpec);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key.getEncoded(), "AES"), new GCMParameterSpec(128, iv));
            return ByteBuffer.wrap(cipher.doFinal(encrypted)).getLong();
        } finally {
            keySpec.clearPassword();
        }
    }

    private static final class CountingProvider extends Provider {
        private CountingProvider() {
            super(COUNTING_PROVIDER, "1.0", "Counts SHA-256 work for nonce processing tests");
            put("MessageDigest." + SHA_256, CountingDigest.class.getName());
        }
    }

    public static final class CountingDigest extends MessageDigestSpi implements Cloneable {
        private final MessageDigest delegate;

        public CountingDigest() throws NoSuchAlgorithmException {
            delegate = MessageDigest.getInstance(SHA_256, delegateProvider);
        }

        private CountingDigest(MessageDigest delegate) {
            this.delegate = delegate;
        }

        @Override
        protected int engineGetDigestLength() {
            return delegate.getDigestLength();
        }

        @Override
        protected void engineUpdate(byte input) {
            delegate.update(input);
        }

        @Override
        protected void engineUpdate(byte[] input, int offset, int length) {
            delegate.update(input, offset, length);
        }

        @Override
        protected byte[] engineDigest() {
            HASH_OPERATIONS.incrementAndGet();
            return delegate.digest();
        }

        @Override
        protected void engineReset() {
            delegate.reset();
        }

        @Override
        public Object clone() throws CloneNotSupportedException {
            return new CountingDigest((MessageDigest) delegate.clone());
        }
    }
}
