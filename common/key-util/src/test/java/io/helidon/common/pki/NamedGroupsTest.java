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

import java.util.List;

import javax.net.ssl.SSLParameters;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class NamedGroupsTest {
    @Test
    void unsupportedRuntimeFailsClosed() {
        assumeTrue(!supportsNamedGroups(), "Runtime supports SSLParameters.setNamedGroups");
        assertThrows(IllegalStateException.class, () -> NamedGroups.configure(new SSLParameters(), List.of("x25519")));
        assertThrows(IllegalStateException.class, () -> NamedGroups.configure(new SSLParameters(), List.of()));
    }

    @Test
    void preservesOrderAndEmptyList() throws Exception {
        assumeTrue(supportsNamedGroups(), "Runtime lacks SSLParameters.setNamedGroups");
        SSLParameters parameters = new SSLParameters();
        NamedGroups.configure(parameters, List.of("secp256r1", "x25519"));
        assertThat(parameters.getClass().getMethod("getNamedGroups").invoke(parameters),
                   is(new String[] {"secp256r1", "x25519"}));
        NamedGroups.configure(parameters, List.of());
        assertThat(parameters.getClass().getMethod("getNamedGroups").invoke(parameters), is(new String[0]));
    }

    @Test
    void rejectsBlankAndDuplicateNames() {
        assumeTrue(supportsNamedGroups(), "Runtime lacks SSLParameters.setNamedGroups");
        assertThrows(IllegalArgumentException.class,
                     () -> NamedGroups.configure(new SSLParameters(), List.of(" ")));
        assertThrows(IllegalArgumentException.class,
                     () -> NamedGroups.configure(new SSLParameters(), List.of("x25519", "x25519")));
    }

    private static boolean supportsNamedGroups() {
        try {
            SSLParameters.class.getMethod("setNamedGroups", String[].class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }
}
