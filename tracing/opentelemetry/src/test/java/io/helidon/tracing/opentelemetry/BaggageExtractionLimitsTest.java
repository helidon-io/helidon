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
package io.helidon.tracing.opentelemetry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.helidon.tracing.HeaderConsumer;
import io.helidon.tracing.HeaderProvider;
import io.helidon.tracing.Span;
import io.helidon.tracing.SpanContext;
import io.helidon.tracing.Tracer;

import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.extension.trace.propagation.JaegerPropagator;
import io.opentelemetry.extension.trace.propagation.OtTracePropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

class BaggageExtractionLimitsTest {
    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final String JAEGER_TRACE = "0af7651916cd43dd8448eb211c80319c:b7ad6b7169203331:0:1";

    @Test
    void w3cBaggageIsBoundedWithoutDroppingTraceContext() {
        Tracer tracer = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());

        // The normal SE server accepts up to 16 KiB of headers; this fits under that limit.
        HeaderProvider oversized = HeaderProvider.create(Map.of("traceparent", List.of(TRACEPARENT),
                                                                "baggage", List.of("key=" + "v".repeat(8189))));
        assertBaggageDropped(tracer, oversized, "key", "baggage");
        HeaderProvider mixedCase = HeaderProvider.create(Map.of("TraceParent", List.of(TRACEPARENT),
                                                            "Baggage", List.of("key=" + "v".repeat(8189))));
        assertBaggageDropped(tracer, mixedCase, "key", "Baggage");

        HeaderProvider allowed = HeaderProvider.create(Map.of("traceparent", List.of(TRACEPARENT),
                                                          "baggage", List.of("key=" + "v".repeat(8188))));
        assertThat("8,192-character baggage is accepted", baggage(tracer, allowed, "key").map(String::length),
                   is(Optional.of(8188)));
    }

    @Test
    void caseAliasedW3cHeadersAreCountedOnce() {
        Tracer tracer = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());
        String baggageValue = "key=" + "v".repeat(4093);
        HeaderProvider aliases = HeaderProvider.create(Map.of("traceparent", List.of(TRACEPARENT),
                                                          "baggage", List.of(baggageValue),
                                                          "Baggage", List.of(baggageValue)));

        assertThat("case aliases expose one logical baggage value", baggage(tracer, aliases, "key").map(String::length),
                   is(Optional.of(4093)));
    }

    @Test
    void caseAliasedW3cHeadersWithDistinctValuesAreBothCounted() {
        Tracer tracer = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("traceparent", List.of(TRACEPARENT));
        headers.put("Baggage", List.of("short=ok"));
        headers.put("baggage", List.of("key=" + "v".repeat(8189)));

        assertBaggageDropped(tracer, new MapHeaderProvider(headers), "key", "baggage");
    }

    @Test
    void w3cBaggageIsBoundedAcrossRepeatedHeadersAndEntries() {
        Tracer tracer = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());
        HeaderProvider repeated = HeaderProvider.create(Map.of("traceparent", List.of(TRACEPARENT),
                                                           "baggage", List.of("key=" + "v".repeat(4092),
                                                                              "next=" + "v".repeat(4092))));
        assertBaggageDropped(tracer, repeated, "key", "baggage");

        StringBuilder entries = new StringBuilder();
        for (int i = 0; i < 65; i++) {
            if (i != 0) {
                entries.append(',');
            }
            entries.append("key").append(i).append("=value");
        }
        HeaderProvider manyEntries = HeaderProvider.create(Map.of("traceparent", List.of(TRACEPARENT),
                                                              "baggage", List.of(entries.toString())));
        assertBaggageDropped(tracer, manyEntries, "key0", "baggage");
    }

    @Test
    void jaegerBaggageIsBoundedForBothFormats() {
        Tracer tracer = tracer(JaegerPropagator.getInstance());
        HeaderProvider oversized = HeaderProvider.create(Map.of("uber-trace-id", List.of(JAEGER_TRACE),
                                                            "jaeger-baggage", List.of("key=" + "v".repeat(8192))));
        assertBaggageDropped(tracer, oversized, "key", "jaeger-baggage");

        Map<String, List<String>> manyKeys = new LinkedHashMap<>();
        manyKeys.put("uber-trace-id", List.of(JAEGER_TRACE));
        for (int i = 0; i < 65; i++) {
            manyKeys.put("uberctx-key" + i, List.of("value"));
        }
        assertBaggageDropped(tracer, HeaderProvider.create(manyKeys), "key0", "uberctx-key0");

        HeaderProvider allowed = HeaderProvider.create(Map.of("uber-trace-id", List.of(JAEGER_TRACE),
                                                          "uberctx-key", List.of("value")));
        assertThat("normal Jaeger baggage", baggage(tracer, allowed, "key"), is(Optional.of("value")));
    }

    @Test
    void otTraceBaggageIsBoundedWhenApplicationEnablesThatPropagator() {
        Tracer tracer = tracer(OtTracePropagator.getInstance());
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("ot-tracer-traceid", List.of("0af7651916cd43dd"));
        headers.put("ot-tracer-spanid", List.of("b7ad6b7169203331"));
        headers.put("ot-tracer-sampled", List.of("true"));
        headers.put("ot-baggage-key", List.of("v".repeat(8193)));
        assertBaggageDropped(tracer, HeaderProvider.create(headers), "key", "ot-baggage-key");

        headers.put("ot-baggage-key", List.of("value"));
        assertThat("normal OtTrace baggage", baggage(tracer, HeaderProvider.create(headers), "key"),
                   is(Optional.of("value")));

        for (int i = 0; i < 65; i++) {
            headers.put("ot-baggage-extra" + i, List.of("value"));
        }
        assertBaggageDropped(tracer, HeaderProvider.create(headers), "key", "ot-baggage-key");
    }

    @Test
    void prefixedBaggageCaseAliasesAreCountedSeparately() {
        // Each three-character key and 4,094-character value contributes 4,097 characters.
        List<String> shared = List.of("v".repeat(4094));
        Map<String, List<String>> jaegerHeaders = new LinkedHashMap<>();
        jaegerHeaders.put("uber-trace-id", List.of(JAEGER_TRACE));
        jaegerHeaders.put("uberctx-Key", shared);
        jaegerHeaders.put("uberctx-key", shared);
        assertBaggageDropped(tracer(JaegerPropagator.getInstance()), HeaderProvider.create(jaegerHeaders),
                             "Key", "uberctx-Key");

        Map<String, List<String>> otTraceHeaders = new LinkedHashMap<>();
        otTraceHeaders.put("ot-tracer-traceid", List.of("0af7651916cd43dd"));
        otTraceHeaders.put("ot-tracer-spanid", List.of("b7ad6b7169203331"));
        otTraceHeaders.put("ot-tracer-sampled", List.of("true"));
        otTraceHeaders.put("ot-baggage-Key", shared);
        otTraceHeaders.put("ot-baggage-key", shared);
        assertBaggageDropped(tracer(OtTracePropagator.getInstance()), HeaderProvider.create(otTraceHeaders),
                             "Key", "ot-baggage-Key");
    }

    @Test
    void validW3cAndJaegerBaggageDoNotShareALengthBudget() {
        Tracer w3cLast = tracer(JaegerPropagator.getInstance(), W3CTraceContextPropagator.getInstance(),
                                W3CBaggagePropagator.getInstance());
        Tracer jaegerLast = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance(),
                                   JaegerPropagator.getInstance());
        HeaderProvider headers = HeaderProvider.create(Map.of("traceparent", List.of(TRACEPARENT),
                                                              "uber-trace-id", List.of(JAEGER_TRACE),
                                                              "baggage", List.of("w3c=" + "a".repeat(4092)),
                                                              "uberctx-jaeger", List.of("b".repeat(4091))));

        // In 1.22.0 each propagator that finds baggage replaces the previous baggage context.
        assertThat("valid W3C baggage survives a second format's budget", baggage(w3cLast, headers, "w3c").map(String::length),
                   is(Optional.of(4092)));
        assertThat("valid Jaeger baggage survives a second format's budget", baggage(jaegerLast, headers, "jaeger")
                           .map(String::length), is(Optional.of(4091)));
    }

    @Test
    void oversizedJaegerOrOtTraceBaggageCannotSuppressW3c() {
        Tracer w3c = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance());
        HeaderProvider jaegerHeaders = HeaderProvider.create(Map.of("traceparent", List.of(TRACEPARENT),
                                                             "baggage", List.of("w3c=value"),
                                                             "uberctx-bad", List.of("v".repeat(8193))));
        assertThat("disabled Jaeger baggage cannot hide valid W3C baggage", baggage(w3c, jaegerHeaders, "w3c"),
                   is(Optional.of("value")));

        Tracer composite = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance(),
                                  JaegerPropagator.getInstance(), OtTracePropagator.getInstance());
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("traceparent", List.of(TRACEPARENT));
        headers.put("uber-trace-id", List.of(JAEGER_TRACE));
        headers.put("ot-tracer-traceid", List.of("0af7651916cd43dd"));
        headers.put("ot-tracer-spanid", List.of("b7ad6b7169203331"));
        headers.put("ot-tracer-sampled", List.of("true"));
        headers.put("baggage", List.of("w3c=value"));
        headers.put("uberctx-bad", List.of("v".repeat(8193)));
        assertThat("oversized Jaeger baggage does not hide W3C baggage", baggage(composite, HeaderProvider.create(headers), "w3c"),
                   is(Optional.of("value")));
        assertBaggageDropped(composite, HeaderProvider.create(headers), "bad", "uberctx-bad");

        headers.remove("uberctx-bad");
        headers.put("ot-baggage-bad", List.of("v".repeat(8193)));
        assertThat("oversized OtTrace baggage does not hide W3C baggage", baggage(composite, HeaderProvider.create(headers), "w3c"),
                   is(Optional.of("value")));
        assertBaggageDropped(composite, HeaderProvider.create(headers), "bad", "ot-baggage-bad");
    }

    @Test
    void oversizedW3cBaggageCannotSuppressJaegerOrOtTrace() {
        Tracer jaeger = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance(),
                               JaegerPropagator.getInstance());
        Tracer otTrace = tracer(W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance(),
                                OtTracePropagator.getInstance());
        HeaderProvider headers = HeaderProvider.create(Map.of("traceparent", List.of(TRACEPARENT),
                                                       "uber-trace-id", List.of(JAEGER_TRACE),
                                                       "ot-tracer-traceid", List.of("0af7651916cd43dd"),
                                                       "ot-tracer-spanid", List.of("b7ad6b7169203331"),
                                                       "ot-tracer-sampled", List.of("true"),
                                                       "baggage", List.of("w3c=" + "v".repeat(8189)),
                                                       "uberctx-jaeger", List.of("value"),
                                                       "ot-baggage-ot", List.of("value")));

        assertThat("oversized W3C baggage is absent", baggage(jaeger, headers, "w3c"), is(Optional.empty()));
        assertThat("valid Jaeger baggage survives oversized W3C baggage", baggage(jaeger, headers, "jaeger"),
                   is(Optional.of("value")));
        assertThat("valid OtTrace baggage survives oversized W3C baggage", baggage(otTrace, headers, "ot"),
                   is(Optional.of("value")));

        HeaderConsumer outbound = HeaderConsumer.create(new LinkedHashMap<>());
        jaeger.inject(jaeger.extract(headers).orElseThrow(), HeaderProvider.empty(), outbound);
        assertThat("oversized W3C key is not forwarded alongside Jaeger baggage", outbound.get("baggage")
                           .orElse(""), not(containsString("w3c=")));
    }

    private static void assertBaggageDropped(Tracer tracer, HeaderProvider inbound, String baggageKey, String header) {
        SpanContext context = tracer.extract(inbound).orElseThrow();
        assertThat("trace context survives invalid " + header, context.traceId(),
                   not(is("00000000000000000000000000000000")));
        Span child = tracer.spanBuilder("child").parent(context).start();
        try {
            assertThat("oversized " + header + " is absent", child.baggage(baggageKey), is(Optional.empty()));
        } finally {
            child.end();
        }

        HeaderConsumer outbound = HeaderConsumer.create(new LinkedHashMap<>());
        tracer.inject(context, HeaderProvider.empty(), outbound);
        assertThat("oversized " + header + " is not forwarded", outbound.contains(header), is(false));
    }

    private static Optional<String> baggage(Tracer tracer, HeaderProvider inbound, String key) {
        Span child = tracer.spanBuilder("child").parent(tracer.extract(inbound).orElseThrow()).start();
        try {
            return child.baggage(key);
        } finally {
            child.end();
        }
    }

    private static Tracer tracer(TextMapPropagator... propagators) {
        OpenTelemetrySdk telemetry = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder().build())
                .setPropagators(ContextPropagators.create(TextMapPropagator.composite(propagators)))
                .build();
        return HelidonOpenTelemetry.create(telemetry, telemetry.getTracer("baggage-limit-test"), Map.of());
    }
}
