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

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Utilities needed by Digest authentication.
 */
final class HttpAuthUtil {
    static final int GCM_TAG_LENGTH = 128;

    // A shared context keeps providers with the same server secret interoperable.
    private static final byte[] NONCE_KEY_CONTEXT = "helidon-http-digest-nonce".getBytes(StandardCharsets.UTF_8);
    private static final int SIZEOF_LONG = Long.SIZE / Byte.SIZE;

    private HttpAuthUtil() {
    }

    static long toLong(byte[] bytes, int offset, final int length) {
        if (length != SIZEOF_LONG || offset + length > bytes.length) {
            throw explainWrongLengthOrOffset(bytes, offset, length, SIZEOF_LONG);
        }
        long l = 0;
        for (int i = offset; i < offset + length; i++) {
            l <<= 8;
            l ^= bytes[i] & 0xFF;
        }
        return l;
    }

    static byte[] toBytes(long val) {
        byte[] b = new byte[8];
        for (int i = 7; i > 0; i--) {
            b[i] = (byte) val;
            val >>>= 8;
        }
        b[0] = (byte) val;
        return b;
    }

    static SecretKey nonceKey(char[] serverSecret) {
        PBEKeySpec keySpec = new PBEKeySpec(serverSecret, NONCE_KEY_CONTEXT, 10000, 256);
        try {
            SecretKeyFactory secretKeyFactory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] keyBytes = secretKeyFactory.generateSecret(keySpec).getEncoded();
            try {
                return new SecretKeySpec(keyBytes, "HmacSHA256");
            } finally {
                Arrays.fill(keyBytes, (byte) 0);
            }
        } catch (GeneralSecurityException e) {
            throw new HttpAuthException("Failed to derive nonce key", e);
        } finally {
            keySpec.clearPassword();
        }
    }

    static Cipher cipher(SecretKey nonceKey, byte[] salt, byte[] nonce, int cipherMode) {
        try {
            // Preserve per-nonce key separation without running a password KDF on untrusted input.
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(nonceKey);
            byte[] keyBytes = mac.doFinal(salt);
            try {
                SecretKeySpec spec = new SecretKeySpec(keyBytes, "AES");
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(cipherMode, spec, new GCMParameterSpec(GCM_TAG_LENGTH, nonce));
                return cipher;
            } finally {
                Arrays.fill(keyBytes, (byte) 0);
            }
        } catch (GeneralSecurityException e) {
            throw new HttpAuthException("Failed to prepare a cipher instance", e);
        }
    }

    static Cipher legacyCipher(char[] serverSecret, byte[] salt, byte[] nonce, int cipherMode) {
        PBEKeySpec keySpec = new PBEKeySpec(serverSecret, salt, 10000, 256);
        try {
            SecretKeyFactory secretKeyFactory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] keyBytes = secretKeyFactory.generateSecret(keySpec).getEncoded();
            try {
                SecretKeySpec spec = new SecretKeySpec(keyBytes, "AES");
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(cipherMode, spec, new GCMParameterSpec(GCM_TAG_LENGTH, nonce));
                return cipher;
            } finally {
                Arrays.fill(keyBytes, (byte) 0);
            }
        } catch (GeneralSecurityException e) {
            throw new HttpAuthException("Failed to prepare a legacy cipher instance", e);
        } finally {
            keySpec.clearPassword();
        }
    }

    private static IllegalArgumentException explainWrongLengthOrOffset(final byte[] bytes,
                                                                       final int offset,
                                                                       final int length,
                                                                       final int expectedLength) {
        String reason;
        if (length != expectedLength) {
            reason = "Wrong length: " + length + ", expected " + expectedLength;
        } else {
            reason = "offset (" + offset + ") + length (" + length + ") exceed the"
                    + " capacity of the array: " + bytes.length;
        }
        return new IllegalArgumentException(reason);
    }
}
