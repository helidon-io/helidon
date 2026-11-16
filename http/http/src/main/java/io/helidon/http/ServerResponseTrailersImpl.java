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

package io.helidon.http;

import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

import io.helidon.common.LazyValue;

class ServerResponseTrailersImpl implements ServerResponseTrailers {
    private final LazyValue<WritableHeaders<?>> delegate;

    ServerResponseTrailersImpl() {
        delegate = LazyValue.create(WritableHeaders::create);
    }

    ServerResponseTrailersImpl(WritableHeaders<?> delegate) {
        this.delegate = LazyValue.create(delegate);
    }

    @Override
    public List<String> all(HeaderName name, Supplier<List<String>> defaultSupplier) {
        return delegate.get().all(name, defaultSupplier);
    }

    @Override
    public boolean contains(HeaderName name) {
        return delegate.get().contains(name);
    }

    @Override
    public boolean contains(Header value) {
        return delegate.get().contains(value);
    }

    @Override
    public Header get(HeaderName name) {
        return delegate.get().get(name);
    }

    @Override
    public int size() {
        return delegate.get().size();
    }

    @Override
    public List<HttpMediaType> acceptedTypes() {
        return delegate.get().acceptedTypes();
    }

    @Override
    public ServerResponseTrailers setIfAbsent(Header header) {
        delegate.get().setIfAbsent(header);
        return this;
    }

    @Override
    public ServerResponseTrailers add(Header header) {
        delegate.get().add(header);
        return this;
    }

    @Override
    public ServerResponseTrailers remove(HeaderName name) {
        delegate.get().remove(name);
        return this;
    }

    @Override
    public ServerResponseTrailers remove(HeaderName name, Consumer<Header> removedConsumer) {
        delegate.get().remove(name, removedConsumer);
        return this;
    }

    @Override
    public ServerResponseTrailers set(Header header) {
        delegate.get().set(header);
        return this;
    }

    @Override
    public ServerResponseTrailers clear() {
        delegate.get().clear();
        return this;
    }

    @Override
    public ServerResponseTrailers from(Headers headers) {
        delegate.get().from(headers);
        return this;
    }

    @Override
    public Iterator<Header> iterator() {
        return delegate.get().iterator();
    }
}
