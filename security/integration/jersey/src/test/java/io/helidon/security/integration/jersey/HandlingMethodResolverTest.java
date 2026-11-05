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

package io.helidon.security.integration.jersey;

import java.lang.reflect.Method;
import java.util.Arrays;

import jakarta.annotation.security.RolesAllowed;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;

class HandlingMethodResolverTest {

    @Test
    void resolvesInheritedMethodRatherThanProxyOverride() throws NoSuchMethodException {
        Method definitionMethod = SecuredBase.class.getDeclaredMethod("get");
        Method proxyMethod = ProxyResource.class.getDeclaredMethod("get");

        Method resolved = HandlingMethodResolver.resolve(SecuredBase.class, definitionMethod, proxyMethod);

        assertThat(resolved, is(definitionMethod));
        assertThat(resolved.getAnnotation(RolesAllowed.class), notNullValue());
    }

    @Test
    void resolvesGenericBridgeToAnnotatedImplementation() throws NoSuchMethodException {
        Method definitionMethod = GenericContract.class.getDeclaredMethod("apply", Object.class);
        Method bridge = bridgeMethod(GenericResource.class, "apply");

        Method resolved = HandlingMethodResolver.resolve(GenericResource.class, definitionMethod, bridge);

        assertThat(resolved.getParameterTypes(), is(new Class<?>[] {String.class}));
        assertThat(resolved.getAnnotation(RolesAllowed.class), notNullValue());
    }

    @Test
    void resolvesCovariantBridgeToUnannotatedOverride() throws NoSuchMethodException {
        Method definitionMethod = CovariantBase.class.getDeclaredMethod("get");
        Method bridge = bridgeMethod(CovariantResource.class, "get");

        Method resolved = HandlingMethodResolver.resolve(CovariantResource.class, definitionMethod, bridge);

        assertThat(resolved.isBridge(), is(false));
        assertThat(resolved.getReturnType(), sameInstance(String.class));
        assertThat(resolved.getAnnotation(RolesAllowed.class), nullValue());
    }

    @Test
    void preservesObservedOverrideWithoutBridge() throws NoSuchMethodException {
        Method definitionMethod = CovariantBase.class.getDeclaredMethod("get");
        Method override = CovariantResource.class.getDeclaredMethod("get");

        assertThat(HandlingMethodResolver.resolve(CovariantResource.class, definitionMethod, override),
                   sameInstance(override));
    }

    private static Method bridgeMethod(Class<?> type, String methodName) {
        return Arrays.stream(type.getDeclaredMethods())
                .filter(method -> method.getName().equals(methodName))
                .filter(Method::isBridge)
                .findFirst()
                .orElseThrow();
    }

    private interface GenericContract<T> {
        String apply(T value);
    }

    private static class SecuredBase {
        @RolesAllowed("admin")
        public String get() {
            return "secured";
        }
    }

    private static final class ProxyResource extends SecuredBase {
        @Override
        public String get() {
            return super.get();
        }
    }

    private static class GenericResource implements GenericContract<String> {
        @Override
        @RolesAllowed("admin")
        public String apply(String value) {
            return value;
        }
    }

    private static class CovariantBase {
        @RolesAllowed("admin")
        public CharSequence get() {
            return "base";
        }
    }

    private static final class CovariantResource extends CovariantBase {
        @Override
        public String get() {
            return "override";
        }
    }
}
