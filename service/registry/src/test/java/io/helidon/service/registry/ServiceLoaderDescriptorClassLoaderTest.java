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

package io.helidon.service.registry;

import java.io.IOException;
import java.io.InputStream;
import java.util.ServiceLoader;

import io.helidon.common.types.TypeName;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;

class ServiceLoaderDescriptorClassLoaderTest {
    @Test
    void sameProviderNameFromDifferentClassLoadersGetsDifferentDescriptors() throws Exception {
        TypeName iface = TypeName.create(Runnable.class);
        ServiceLoader.Provider<Object> first = provider(loadIsolated());
        ServiceLoader.Provider<Object> second = provider(loadIsolated());

        assertThat(first.type().getName(), org.hamcrest.Matchers.is(second.type().getName()));
        assertThat(first.type(), not(sameInstance(second.type())));

        ServiceDescriptor<Object> firstDescriptor = ServiceLoader__ServiceDescriptor.create(iface, first, 1);
        ServiceDescriptor<Object> secondDescriptor = ServiceLoader__ServiceDescriptor.create(iface, second, 1);
        assertThat(secondDescriptor, not(sameInstance(firstDescriptor)));
        assertThat(secondDescriptor.instantiate(null, null).getClass(), sameInstance(second.type()));

        // same provider type still yields the same instance
        assertThat(ServiceLoader__ServiceDescriptor.create(iface, first, 1), sameInstance(firstDescriptor));
    }

    private static ServiceLoader.Provider<Object> provider(Class<?> type) {
        return new ServiceLoader.Provider<>() {
            @Override
            public Class<? extends Object> type() {
                return type;
            }

            @Override
            public Object get() {
                try {
                    return type.getDeclaredConstructor().newInstance();
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    private static Class<?> loadIsolated() throws Exception {
        return new IsolatedLoader().loadClass(IsolatedProvider.class.getName());
    }

    private static final class IsolatedLoader extends ClassLoader {
        private IsolatedLoader() {
            super(ServiceLoaderDescriptorClassLoaderTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(IsolatedProvider.class.getName())) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                        byte[] bytes = in.readAllBytes();
                        c = defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                return c;
            }
        }
    }
}
