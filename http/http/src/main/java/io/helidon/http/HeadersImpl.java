/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import java.util.function.Supplier;

@SuppressWarnings("unchecked")
class HeadersImpl<T extends WritableHeaders<T>> implements WritableHeaders<T> {
    static final int KNOWN_HEADER_SIZE = HeaderNameEnum.values().length;

    private long knownHeaderIndices;
    private BitSet highKnownHeaderIndices;

    // custom (unknown) headers are slower
    private Map<HeaderName, Header> customHeaders = null;
    // Empty and custom-only headers do not need storage for known header names.
    private Header[] knownHeaders;

    HeadersImpl() {
    }

    HeadersImpl(Headers headers) {
        for (Header header : headers) {
            set(header);
        }
    }

    @Override
    public List<String> all(HeaderName name, Supplier<List<String>> defaultSupplier) {
        Header headerValue = findOrNull(name);
        if (headerValue == null) {
            return defaultSupplier.get();
        }
        return headerValue.allValues();
    }

    @Override
    public boolean contains(HeaderName name) {
        return findOrNull(name) != null;
    }

    @Override
    public boolean contains(Header headerWithValue) {
        Header headerValue = findOrNull(headerWithValue.headerName());
        if (headerValue == null) {
            return false;
        }
        if (headerWithValue.valueCount() == 1 && headerValue.valueCount() == 1) {
            // just a string compare instead of list compare
            return headerWithValue.get().equals(headerValue.get());
        }
        return headerWithValue.allValues().equals(headerValue.allValues());
    }

    @Override
    public Header get(HeaderName name) {
        Header headerValue = findOrNull(name);
        if (headerValue == null) {
            throw new NoSuchElementException("Header " + name + " is not present in these headers");
        }
        return headerValue;
    }

    @Override
    public int size() {
        return (customHeaders == null ? 0 : customHeaders.size())
                + Long.bitCount(knownHeaderIndices)
                + (highKnownHeaderIndices == null ? 0 : highKnownHeaderIndices.cardinality());
    }

    @Override
    public List<HttpMediaType> acceptedTypes() {
        if (contains(HeaderNames.ACCEPT)) {
            List<String> accepts = get(HeaderNames.ACCEPT).allValues(true);

            List<HttpMediaType> mediaTypes = new ArrayList<>(accepts.size());
            for (String accept : accepts) {
                mediaTypes.add(HttpMediaType.create(accept));
            }
            Collections.sort(mediaTypes);
            return mediaTypes;
        } else {
            return List.of();
        }
    }

    @Override
    public Iterator<Header> iterator() {
        return new HeaderIterator();
    }

    @Override
    public T setIfAbsent(Header header) {
        Header found = findOrNull(header.headerName());
        if (found == null) {
            set(header);
        }

        return (T) this;
    }

    @Override
    public T add(Header header) {
        HeaderName name = header.headerName();
        Header headerValue = findOrNull(name);
        if (headerValue == null) {
            set(header);
        } else {
            HeaderWriteable writable;

            if (headerValue instanceof HeaderWriteable hvw) {
                writable = hvw;
            } else {
                writable = HeaderWriteable.create(headerValue);
            }
            for (String value : header.allValues()) {
                writable.addValue(value);
            }
            if (writable != headerValue) {
                set(writable);
            }
        }
        return (T) this;
    }

    @Override
    public T remove(HeaderName name) {
        doRemove(name);
        return (T) this;
    }

    @Override
    public T remove(HeaderName name, Consumer<Header> removedConsumer) {
        Header remove = doRemove(name);
        if (remove != null) {
            removedConsumer.accept(remove);
        }
        return (T) this;
    }

    @Override
    public T set(Header header) {
        HeaderName name = header.headerName();

        Header usedHeader = header;
        if (header instanceof HeaderValueLazy) {
            // use it directly (lazy values are write once)
        } else if (header instanceof HeaderWriteable) {
            // we must create a new instance, as we risk modifying state of the provided header
            usedHeader = new HeaderValueCopy(header);
        }
        int index = name.index();
        if (index == -1) {
            customHeaders().put(name, usedHeader);
        } else {
            if (knownHeaders == null) {
                knownHeaders = new Header[KNOWN_HEADER_SIZE];
            }
            knownHeaders[index] = usedHeader;
            if (index < Long.SIZE) {
                knownHeaderIndices |= 1L << index;
            } else {
                if (highKnownHeaderIndices == null) {
                    highKnownHeaderIndices = new BitSet(KNOWN_HEADER_SIZE - Long.SIZE);
                }
                highKnownHeaderIndices.set(index - Long.SIZE);
            }
        }
        return (T) this;
    }

    @Override
    public T clear() {
        if (knownHeaders != null) {
            Arrays.fill(knownHeaders, null);
        }
        knownHeaderIndices = 0;
        if (highKnownHeaderIndices != null) {
            highKnownHeaderIndices.clear();
        }
        if (customHeaders != null) {
            customHeaders.clear();
        }
        return (T) this;
    }

    @Override
    public T from(Headers headers) {
        for (Header header : headers) {
            set(header);
        }
        return (T) this;
    }

    @Override
    public String toString() {
        StringBuilder builder = new StringBuilder();

        for (Header headerValue : this) {
            for (String value : headerValue.allValues()) {
                builder.append(headerValue.name())
                        .append(": ");
                if (headerValue.sensitive()) {
                    builder.append("*".repeat(value.length()));
                } else {
                    builder.append(value);
                }
                List<String> details = new ArrayList<>(2);
                if (headerValue.sensitive()) {
                    details.add("sensitive");
                }
                if (headerValue.changing()) {
                    details.add("changing");
                }
                if (!details.isEmpty()) {
                    builder.append(" (");
                    builder.append(String.join(", ", details));
                    builder.append(")");
                }
                builder.append("\n");
            }
        }

        return builder.toString();
    }

    public Header doRemove(HeaderName name) {
        int index = name.index();
        if (index > -1) {
            if (knownHeaders == null || index >= knownHeaders.length) {
                return null;
            }
            Header value = knownHeaders[index];
            knownHeaders[index] = null;
            if (index < Long.SIZE) {
                knownHeaderIndices &= ~(1L << index);
            } else if (highKnownHeaderIndices != null) {
                highKnownHeaderIndices.clear(index - Long.SIZE);
            }
            return value;
        }
        return customHeaders == null ? null : customHeaders.remove(name);
    }

    private Header findOrNull(HeaderName name) {
        int index = name.index();

        if (index > -1) {
            return knownHeaders == null || index >= knownHeaders.length ? null : knownHeaders[index];
        }

        return customHeaders == null ? null : customHeaders.get(name);
    }

    private Map<HeaderName, Header> customHeaders() {
        if (customHeaders == null) {
            customHeaders = new HashMap<>();
        }
        return customHeaders;
    }

    private int nextKnownHeaderIndex(int fromIndex) {
        if (fromIndex < Long.SIZE) {
            long remaining = knownHeaderIndices & (-1L << fromIndex);
            if (remaining != 0) {
                return Long.numberOfTrailingZeros(remaining);
            }
        }
        if (highKnownHeaderIndices == null) {
            return -1;
        }
        int highIndex = highKnownHeaderIndices.nextSetBit(Math.max(0, fromIndex - Long.SIZE));
        return highIndex < 0 ? -1 : highIndex + Long.SIZE;
    }

    private class HeaderIterator implements Iterator<Header> {
        private final Iterator<Header> customHeadersIterator = customHeaders == null || customHeaders.isEmpty()
                ? Collections.emptyIterator()
                : customHeaders.values().iterator();

        private int nextKnown = nextKnownHeaderIndex(0);

        @Override
        public boolean hasNext() {
            if (nextKnown >= 0) {
                return true;
            }
            return customHeadersIterator.hasNext();
        }

        @Override
        public Header next() {
            if (nextKnown >= 0) {
                Header header = knownHeaders[nextKnown];
                nextKnown = nextKnownHeaderIndex(nextKnown + 1);
                return header;
            }

            return customHeadersIterator.next();
        }
    }
}
