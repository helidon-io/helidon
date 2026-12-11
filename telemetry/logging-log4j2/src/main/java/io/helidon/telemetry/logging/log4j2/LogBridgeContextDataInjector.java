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

import io.helidon.common.Api;
import io.helidon.telemetry.logging.LogBridgeContext;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.instrumentation.log4j.appender.v2_17.OpenTelemetryAppenderContextDataInjector;
import org.apache.logging.log4j.core.ContextDataInjector;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.impl.ContextDataFactory;
import org.apache.logging.log4j.util.ReadOnlyStringMap;
import org.apache.logging.log4j.util.StringMap;

/**
 * Captures producer context before native asynchronous delivery. Selected by Log4j's component
 * properties at bootstrap; an application-provided injector must delegate to this implementation.
 * Captured contexts preserve OpenTelemetry access while rendering opaquely in native MDC layouts.
 * Parameters of the implemented methods follow Log4j's native contract, including optional configuration properties.
 */
@Api.Preview
public final class LogBridgeContextDataInjector implements ContextDataInjector {
    private static final String CONTEXT = "helidon.otel.logging.context";
    private final ContextDataInjector delegate = new OpenTelemetryAppenderContextDataInjector();

    /**
     * Constructor required by Log4j's context-data injector factory.
     */
    public LogBridgeContextDataInjector() {
    }

    @Override
    public StringMap injectContextData(List<Property> properties, StringMap reusable) {
        var data = delegate.injectContextData(properties, reusable);
        var context = LogBridgeContext.captureContext();
        return context == Context.root() ? data : capture(data, context);
    }

    @Override
    public ReadOnlyStringMap rawContextData() {
        var data = delegate.rawContextData();
        var context = LogBridgeContext.captureContext();
        return context == Context.root() ? data : capture(data, context);
    }

    static Context context(LogEvent event) {
        Object value = event.getContextData().getValue(CONTEXT);
        return value instanceof CapturedContext captured ? captured.delegate : LogBridgeContext.captureContext();
    }

    private static StringMap capture(ReadOnlyStringMap data, Context context) {
        var result = ContextDataFactory.createContextData(data.size() + 1);
        var captured = new CapturedContext(context);
        // The upstream injector also adds a Context. Redact both carriers for native MDC layouts,
        // while retaining the Context interface expected by the upstream OpenTelemetry appender.
        data.forEach((key, value) -> result.putValue(key, value instanceof Context original
                ? original == context ? captured : new CapturedContext(original) : value));
        result.putValue(CONTEXT, captured);
        return result;
    }

    private static final class CapturedContext implements Context {
        private final Context delegate;

        private CapturedContext(Context delegate) {
            this.delegate = delegate;
        }

        @Override
        public <V> V get(ContextKey<V> key) {
            return delegate.get(key);
        }

        @Override
        public <V> Context with(ContextKey<V> key, V value) {
            return new CapturedContext(delegate.with(key, value));
        }

        @Override
        public String toString() {
            return "[captured OpenTelemetry context]";
        }
    }
}
