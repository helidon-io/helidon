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

package io.helidon.declarative.codegen;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Optional;

import io.helidon.common.Api;
import io.helidon.common.types.Annotation;
import io.helidon.common.types.Annotations;
import io.helidon.common.types.TypeName;

/**
 * Utilities of Declarative code generators.
 */
@Api.Internal
public class DeclarativeUtils {
    // Leave room for the service descriptor and nested class suffixes.
    private static final int MAX_GENERATED_CLASS_NAME_UTF8_BYTES = 200;

    private DeclarativeUtils() {
    }

    /**
     * Find an annotation that is of the provided type, even it is a meta annotation of one of the annotations present.
     *
     * @param annotations    set of annotations on the element
     * @param metaAnnotation type of the meta annotation we are looking for
     * @return the meta annotation instance, or empty optional if not found
     */
    public static Optional<Annotation> findMetaAnnotated(Collection<Annotation> annotations,
                                                         TypeName metaAnnotation) {
        for (Annotation annotation : annotations) {
            if (annotation.typeName().equals(metaAnnotation)) {
                return Optional.of(annotation);
            }
            if (annotation.hasMetaAnnotation(metaAnnotation)) {
                return Annotations.findFirst(metaAnnotation, annotation.metaAnnotations());
            }
        }
        return Optional.empty();
    }

    /**
     * Combine paths ensuring a single "/" between the two paths.
     *
     * @param first  fist path, with possible trailing slash
     * @param second second path with possible leading slash
     * @return combined result with slash
     */
    public static String combinePaths(String first, String second) {
        if (first.endsWith("/")) {
            if (second.startsWith("/")) {
                return first + second.substring(1);
            }
            return first + second;
        }
        if (second.startsWith("/")) {
            return first + second;
        }
        return first + "/" + second;
    }

    /**
     * Create a stable generated class name from a readable prefix and an identity.
     *
     * @param prefix   readable part of the class name
     * @param marker   separator and generated class kind
     * @param identity stable identity of the generated class
     * @return generated class name
     */
    public static String generatedClassName(String prefix, String marker, String identity) {
        String suffix = marker + stableIdentifier(identity);
        int prefixBytes = MAX_GENERATED_CLASS_NAME_UTF8_BYTES - suffix.getBytes(StandardCharsets.UTF_8).length;
        return utf8Prefix(prefix, prefixBytes) + suffix;
    }

    private static String stableIdentifier(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String utf8Prefix(String value, int maxBytes) {
        int byteCount = 0;
        int end = 0;
        while (end < value.length()) {
            int codePoint = value.codePointAt(end);
            int codePointBytes = utf8Length(codePoint);
            if (byteCount + codePointBytes > maxBytes) {
                break;
            }
            byteCount += codePointBytes;
            end += Character.charCount(codePoint);
        }
        return value.substring(0, end);
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }
}
