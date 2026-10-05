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
package io.helidon.tracing.opentelemetry;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.StreamSupport;

import io.helidon.config.Config;
import io.helidon.tracing.HeaderConsumer;
import io.helidon.tracing.HeaderProvider;
import io.helidon.tracing.Span;
import io.helidon.tracing.SpanContext;
import io.helidon.tracing.Tracer;
import io.helidon.tracing.TracerBuilder;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;

class OpenTelemetryTracer implements Tracer {
    private static final int MAX_BAGGAGE_LENGTH = 8192;
    private static final int MAX_BAGGAGE_ENTRIES = 64;
    private static final int W3C_BAGGAGE = 0;
    private static final int JAEGER_BAGGAGE = 1;
    private static final int OT_TRACE_BAGGAGE = 2;
    private static final int BAGGAGE_FORMAT_COUNT = 3;
    private static final TextMapGetter GETTER = new Getter();
    private static final TextMapSetter SETTER = new Setter();
    private final OpenTelemetry telemetry;
    private final io.opentelemetry.api.trace.Tracer delegate;
    private final boolean enabled;
    private final TextMapPropagator propagator;
    private final Map<String, String> tags;

    OpenTelemetryTracer(OpenTelemetry telemetry, io.opentelemetry.api.trace.Tracer tracer, Map<String, String> tags) {
        this.telemetry = telemetry;
        this.delegate = tracer;
        this.enabled = !tracer.getClass().getSimpleName().equals("DefaultTracer");
        this.propagator = telemetry.getPropagators().getTextMapPropagator();
        this.tags = tags;
    }

    static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public Span.Builder<?> spanBuilder(String name) {
        OpenTelemetrySpanBuilder builder = new OpenTelemetrySpanBuilder(delegate.spanBuilder(name));
        tags.forEach(builder::tag);
        return builder;
    }

    @Override
    public Optional<SpanContext> extract(HeaderProvider headersProvider) {
        Context context = propagator.extract(Context.current(), limitBaggage(headersProvider), GETTER);

        // OTel Span.current() returns a no-op span if there is no current one. Use fromContextOrNull instead to distinguish.
        io.opentelemetry.api.trace.Span otelSpan = io.opentelemetry.api.trace.Span.fromContextOrNull(context);
        return Optional.ofNullable(otelSpan)
                .map(span -> new OpenTelemetrySpanContext(context));
    }

    @Override
    public void inject(SpanContext spanContext, HeaderProvider inboundHeadersProvider, HeaderConsumer outboundHeadersConsumer) {
        propagator.inject(((OpenTelemetrySpanContext) spanContext).openTelemetry(), outboundHeadersConsumer, SETTER);
    }

    @Override
    public <T> T unwrap(Class<T> tracerClass) {
        if (tracerClass.isAssignableFrom(delegate.getClass())) {
            return tracerClass.cast(delegate);
        }
        throw new IllegalArgumentException("Cannot provide an instance of " + tracerClass.getName()
                                                   + ", telemetry tracer is: " + delegate.getClass().getName());
    }

    // The upstream propagators in this release do not limit baggage. Discard all baggage in a
    // format if its limit is exceeded so that no oversized or partially trusted baggage is forwarded.
    private static HeaderProvider limitBaggage(HeaderProvider headers) {
        int[] counts = null;
        int discardedFormats = 0;
        String firstBaggageKey = null;
        Iterable<String> firstBaggageValues = null;
        TreeMap<String, IdentityHashMap<Iterable<String>, Boolean>> countedKeys = null;
        headerLoop:
        for (String key : headers.keys()) {
            int format = baggageFormat(key);
            if (format < 0 || (discardedFormats & (1 << format)) != 0) {
                continue;
            }
            Iterable<String> values = headers.getAll(key);
            // Only W3C baggage aliases are deduplicated; legacy propagators can inspect prefixed keys separately.
            if (format == W3C_BAGGAGE) {
                // Providers may expose case aliases with either shared or distinct value lists.
                if (firstBaggageKey == null) {
                    firstBaggageKey = key;
                    firstBaggageValues = values;
                } else if (countedKeys == null) {
                    if (firstBaggageKey.equalsIgnoreCase(key) && firstBaggageValues == values) {
                        continue;
                    }
                    countedKeys = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    IdentityHashMap<Iterable<String>, Boolean> firstValues = new IdentityHashMap<>();
                    firstValues.put(firstBaggageValues, Boolean.TRUE);
                    countedKeys.put(firstBaggageKey, firstValues);
                }
                if (countedKeys != null && countedKeys.computeIfAbsent(key, ignored -> new IdentityHashMap<>())
                        .put(values, Boolean.TRUE) != null) {
                    continue;
                }
            }
            if (counts == null) {
                counts = new int[BAGGAGE_FORMAT_COUNT * 2];
            }
            int prefixLength = format == W3C_BAGGAGE || key.equalsIgnoreCase("jaeger-baggage")
                    ? 0 : format == JAEGER_BAGGAGE ? 8 : 11;
            int keyLength = prefixLength == 0 ? 0 : key.length() - prefixLength;
            if (keyLength > MAX_BAGGAGE_LENGTH - counts[format]) {
                discardedFormats |= 1 << format;
                continue;
            }
            for (String value : values) {
                if (value == null) {
                    continue;
                }
                if (value.length() > MAX_BAGGAGE_LENGTH - counts[format] - keyLength) {
                    discardedFormats |= 1 << format;
                    continue headerLoop;
                }
                counts[format] += keyLength + value.length();
                int entriesIndex = format + BAGGAGE_FORMAT_COUNT;
                if (++counts[entriesIndex] > MAX_BAGGAGE_ENTRIES) {
                    discardedFormats |= 1 << format;
                    continue headerLoop;
                }
                if (prefixLength == 0) {
                    // Both W3C baggage and the legacy Jaeger baggage header contain comma-separated entries.
                    for (int i = 0; i < value.length(); i++) {
                        if (value.charAt(i) == ',' && ++counts[entriesIndex] > MAX_BAGGAGE_ENTRIES) {
                            discardedFormats |= 1 << format;
                            continue headerLoop;
                        }
                    }
                }
            }
        }
        return discardedFormats == 0 ? headers : new WithoutBaggage(headers, discardedFormats);
    }

    private static int baggageFormat(String key) {
        if (key.equalsIgnoreCase("baggage")) {
            return W3C_BAGGAGE;
        }
        if (key.equalsIgnoreCase("jaeger-baggage") || key.regionMatches(true, 0, "uberctx-", 0, 8)) {
            return JAEGER_BAGGAGE;
        }
        if (key.regionMatches(true, 0, "ot-baggage-", 0, 11)) {
            return OT_TRACE_BAGGAGE;
        }
        return -1;
    }

    static class Builder implements TracerBuilder<Builder> {
        private OpenTelemetry ot;
        private String serviceName = "helidon-service";
        private boolean registerGlobal;

        @Override
        public Tracer build() {
            if (ot == null) {
                ot = GlobalOpenTelemetry.get();
            }
            io.opentelemetry.api.trace.Tracer tracer = ot.getTracer(serviceName);
            Tracer result = new OpenTelemetryTracer(ot, tracer, Map.of());
            if (registerGlobal) {
                Tracer.global(result);
            }
            return result;
        }

        Builder openTelemetry(OpenTelemetry ot) {
            this.ot = ot;
            return this;
        }

        @Override
        public Builder serviceName(String name) {
            this.serviceName = name;
            return this;
        }

        @Override
        public Builder collectorProtocol(String protocol) {
            return this;
        }

        @Override
        public Builder collectorPort(int port) {
            return this;
        }

        @Override
        public Builder collectorHost(String host) {
            return this;
        }

        @Override
        public Builder collectorPath(String path) {
            return this;
        }

        @Override
        public Builder addTracerTag(String key, String value) {
            return this;
        }

        @Override
        public Builder addTracerTag(String key, Number value) {
            return this;
        }

        @Override
        public Builder addTracerTag(String key, boolean value) {
            return this;
        }

        @Override
        public Builder config(Config config) {
            return this;
        }

        @Override
        public Builder enabled(boolean enabled) {
            return this;
        }

        @Override
        public Builder registerGlobal(boolean global) {
            this.registerGlobal = global;
            return this;
        }

        @Override
        public <B> B unwrap(Class<B> builderClass) {
            if (builderClass.isAssignableFrom(getClass())) {
                return builderClass.cast(this);
            }
            throw new IllegalArgumentException("Cannot unwrap " + builderClass + " from Opentelmetry tracer builder.");
        }
    }

    private static class Getter implements TextMapGetter<HeaderProvider> {
        @Override
        public Iterable<String> keys(HeaderProvider headerProvider) {
            return headerProvider.keys();
        }

        @Override
        public String get(HeaderProvider headerProvider, String s) {
            return headerProvider.get(s).orElse(null);
        }
    }

    private static class Setter implements TextMapSetter<HeaderConsumer> {
        @Override
        public void set(HeaderConsumer carrier, String key, String value) {
            carrier.set(key, value);
        }
    }

    private static class WithoutBaggage implements HeaderProvider {
        private final HeaderProvider delegate;
        private final int discardedFormats;

        private WithoutBaggage(HeaderProvider delegate, int discardedFormats) {
            this.delegate = delegate;
            this.discardedFormats = discardedFormats;
        }

        @Override
        public Iterable<String> keys() {
            return () -> StreamSupport.stream(delegate.keys().spliterator(), false)
                    .filter(this::includes)
                    .iterator();
        }

        @Override
        public Optional<String> get(String key) {
            return includes(key) ? delegate.get(key) : Optional.empty();
        }

        @Override
        public Iterable<String> getAll(String key) {
            return includes(key) ? delegate.getAll(key) : List.of();
        }

        @Override
        public boolean contains(String key) {
            return includes(key) && delegate.contains(key);
        }

        private boolean includes(String key) {
            int format = baggageFormat(key);
            return format < 0 || (discardedFormats & (1 << format)) == 0;
        }
    }
}
