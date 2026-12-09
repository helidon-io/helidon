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
package io.helidon.common.pki;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Objects;

import javax.net.ssl.SSLParameters;

/**
 * Configures TLS named groups on runtimes that provide the SSL parameters API.
 */
public final class NamedGroups {
    private static final Method SET_NAMED_GROUPS = setter();

    private NamedGroups() {
    }

    /**
     * Configure ordered key exchange groups. Providers determine support for individual names and this setting.
     * An empty list disables named-group negotiation on providers that honor it.
     *
     * @param parameters SSL parameters to update
     * @param groups ordered, nonblank, unique group names
     * @throws IllegalStateException if the runtime does not provide the named-groups API
     * @throws IllegalArgumentException if a group name is blank or repeated
     */
    public static void configure(SSLParameters parameters, List<String> groups) {
        Objects.requireNonNull(parameters);
        Objects.requireNonNull(groups);
        if (SET_NAMED_GROUPS == null) {
            throw new IllegalStateException("TLS named-groups configuration requires SSLParameters.setNamedGroups support");
        }
        try {
            SET_NAMED_GROUPS.invoke(parameters, (Object) groups.toArray(new String[0]));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot configure TLS named groups", e);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw new IllegalStateException("Cannot configure TLS named groups", e.getCause());
        }
    }

    private static Method setter() {
        try {
            return SSLParameters.class.getMethod("setNamedGroups", String[].class);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }
}
