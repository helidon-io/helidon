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
package io.helidon.telemetry.logging.log4j2;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.telemetry.logging.LogBridgeContext;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import org.apache.logging.log4j.core.ContextDataInjector;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.impl.ContextDataFactory;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.core.impl.ThreadContextDataInjector;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.logging.log4j.core.lookup.ContextMapLookup;
import org.apache.logging.log4j.core.util.ContextDataProvider;
import org.apache.logging.log4j.util.ReadOnlyStringMap;
import org.apache.logging.log4j.util.SortedArrayStringMap;
import org.apache.logging.log4j.util.StringMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;

class LogBridgeContextDataInjectorTest {
    private static final String DELEGATE = "otel.instrumentation.log4j-appender.context-data-injector.delegate";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rootContextReusesDelegateDataWithoutChangingIt(boolean frozen) {
        var injector = injector(frozen);
        try (var _ = Context.root().makeCurrent()) {
            assertThat(injector.rawContextData(), sameInstance(Delegate.data));
            assertThat(Delegate.data.size(), is(1));
            assertThat(Delegate.data.<String>getValue("application"), is("value"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void producerContextIsCapturedWithoutChangingDelegateData(boolean frozen) {
        var injector = injector(frozen);
        var producer = Context.root().with(ContextKey.named("producer"), "value");
        ReadOnlyStringMap captured;
        try (var _ = producer.makeCurrent()) {
            captured = injector.rawContextData();
        }
        assertThat(LogBridgeContextDataInjector.context(event(captured)), sameInstance(producer));
        assertThat(captured.<String>getValue("application"), is("value"));
        assertThat(Delegate.data.size(), is(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exportSuppressionSurvivesRawContextCapture(boolean frozen) {
        var injector = injector(frozen);
        ReadOnlyStringMap captured;
        try (var _ = LogBridgeContext.suppressLogging()) {
            captured = injector.rawContextData();
        }
        var calls = new AtomicInteger();
        var context = new LogBridgeContext(OpenTelemetry.noop()) {
            @Override
            protected void runIfActive(Runnable operation) {
                operation.run();
            }
        };
        context.publish("custom-exporter", LogBridgeContextDataInjector.context(event(captured)), calls::incrementAndGet);
        assertThat(calls.get(), is(0));
        context.publish("application", calls::incrementAndGet);
        assertThat(calls.get(), is(1));
        assertThat(Delegate.data.size(), is(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeMdcLayoutsDoNotRevealProducerContext(boolean raw) {
        var injector = injector(false);
        var producer = Context.root().with(ContextKey.named("private-producer-key"), "secret-producer-value");
        ReadOnlyStringMap data;
        try (var _ = producer.makeCurrent()) {
            data = raw ? injector.rawContextData() : injector.injectContextData(List.of(), new SortedArrayStringMap());
        }
        var record = event(data);
        String rendered = PatternLayout.newBuilder().withPattern("%X").build().toSerializable(record);
        assertThat(rendered, containsString("application=value"));
        assertThat(rendered, not(containsString("private-producer-key")));
        assertThat(rendered, not(containsString("secret-producer-value")));
        assertThat(LogBridgeContextDataInjector.context(record), sameInstance(producer));
    }

    @Test
    void nativeLookupIncludesProviderOnlyValues() {
        var providers = ThreadContextDataInjector.contextDataProviders;
        ContextDataProvider provider = () -> Map.of("provider-only", "provided");
        providers.add(provider);
        try {
            assertThat(new ContextMapLookup().lookup("provider-only"), is("provided"));
        } finally {
            providers.remove(provider);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeMdcPreservesApplicationEntries(boolean raw) {
        var application = Context.root().with(ContextKey.named("application-key"), "application-value");
        var injector = injector(true, Map.of("helidon.otel.logging.context", "application-owned",
                                            "otel.internal.context", "also-application-owned",
                                            "otel.internal.context.1", "first-alternate-owned",
                                            "application-context", application));
        var producer = Context.root().with(ContextKey.named("producer"), "value");
        try (var _ = producer.makeCurrent()) {
            var data = raw ? injector.rawContextData() : injector.injectContextData(List.of(), new SortedArrayStringMap());
            var record = event(data);
            String rendered = PatternLayout.newBuilder().withPattern("%X").build().toSerializable(record);
            assertThat(rendered, containsString("helidon.otel.logging.context=application-owned"));
            assertThat(rendered, containsString("otel.internal.context=also-application-owned"));
            assertThat(rendered, containsString("otel.internal.context.1=first-alternate-owned"));
            assertThat(record.getContextData().<Context>getValue("application-context"), sameInstance(application));
            assertThat(LogBridgeContextDataInjector.context(record), sameInstance(producer));
        }
    }

    private static Log4jLogEvent event(ReadOnlyStringMap data) {
        return Log4jLogEvent.newBuilder().setContextData(ContextDataFactory.createContextData(data)).build();
    }

    private static LogBridgeContextDataInjector injector(boolean frozen) {
        return injector(frozen, Map.of("application", "value"));
    }

    private static LogBridgeContextDataInjector injector(boolean frozen, Map<String, ?> entries) {
        // Initialize native event machinery before temporarily selecting our test delegate.
        Log4jLogEvent.newBuilder().build();
        var data = new SortedArrayStringMap();
        entries.forEach(data::putValue);
        if (frozen) {
            data.freeze();
        }
        Delegate.data = data;
        String previous = System.setProperty(DELEGATE, Delegate.class.getName());
        try {
            // Exercise custom native context data through the configured delegate.
            return new LogBridgeContextDataInjector();
        } finally {
            if (previous == null) {
                System.clearProperty(DELEGATE);
            } else {
                System.setProperty(DELEGATE, previous);
            }
        }
    }

    public static class Delegate implements ContextDataInjector {
        private static ReadOnlyStringMap data;

        @Override
        public StringMap injectContextData(List<Property> properties, StringMap reusable) {
            return ContextDataFactory.createContextData(data);
        }

        @Override
        public ReadOnlyStringMap rawContextData() {
            return data;
        }
    }
}
