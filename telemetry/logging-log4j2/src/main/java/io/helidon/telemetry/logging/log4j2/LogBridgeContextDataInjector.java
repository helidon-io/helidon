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
import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.core.ContextDataInjector;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.impl.ContextDataFactory;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.core.impl.ThreadContextDataInjector;
import org.apache.logging.log4j.core.util.Loader;
import org.apache.logging.log4j.spi.CopyOnWrite;
import org.apache.logging.log4j.spi.DefaultThreadContextMap;
import org.apache.logging.log4j.status.StatusLogger;
import org.apache.logging.log4j.util.PropertiesUtil;
import org.apache.logging.log4j.util.ReadOnlyStringMap;
import org.apache.logging.log4j.util.StringMap;

/**
 * Captures producer context before native asynchronous delivery. Selected by Log4j's component
 * properties at bootstrap; an application-provided injector must delegate to this implementation.
 * Captured contexts preserve OpenTelemetry access while rendering opaquely in native MDC layouts.
 * The implemented methods follow Log4j's native contract, including optional configuration properties and
 * a null value for an absent lookup key.
 */
@Api.Preview
public final class LogBridgeContextDataInjector implements ContextDataInjector {
    // The upstream OpenTelemetry appender reads its producer Context at this key.
    private static final String OTEL_CONTEXT = "otel.internal.context";
    private static final String DELEGATE_PROPERTY = "otel.instrumentation.log4j-appender.context-data-injector.delegate";
    private static final CapturedContext ROOT = new CapturedContext(Context.root());
    private final ContextDataInjector delegate = createDelegate();

    /**
     * Constructor required by Log4j's context-data injector factory.
     */
    public LogBridgeContextDataInjector() {
    }

    @Override
    public StringMap injectContextData(List<Property> properties, StringMap reusable) {
        var data = delegate.injectContextData(properties, reusable);
        var result = data == reusable && !data.isFrozen() ? data : copyForCapture(data);
        capture(result, LogBridgeContext.captureContext());
        return result;
    }

    @Override
    public ReadOnlyStringMap rawContextData() {
        var data = delegate.rawContextData();
        var context = LogBridgeContext.captureContext();
        if (context == ROOT.delegate) {
            return data;
        }
        var result = copyForCapture(data);
        capture(result, context);
        return result;
    }

    @Override
    public Object getValue(String key) {
        return delegate.getValue(key);
    }

    static Context context(LogEvent event) {
        var data = event.getContextData();
        Object value = data.getValue(carrierKey(data));
        return value instanceof CapturedContext captured ? captured.delegate : LogBridgeContext.captureContext();
    }

    static LogEvent forOpenTelemetry(LogEvent event) {
        var data = event.getContextData();
        if (!data.containsKey(OTEL_CONTEXT) || data.getValue(OTEL_CONTEXT) instanceof CapturedContext) {
            return event;
        }
        if (data.getValue(carrierKey(data)) instanceof CapturedContext captured) {
            // Put the carrier where the upstream appender expects it on a copy for that appender only.
            var copy = ContextDataFactory.createContextData(data);
            copy.putValue(OTEL_CONTEXT, captured);
            return new Log4jLogEvent.Builder(event).setContextData(copy).build();
        }
        return event;
    }

    private static ContextDataInjector createDelegate() {
        String configured = PropertiesUtil.getProperties().getStringProperty(DELEGATE_PROPERTY);
        if (configured != null && !configured.equals(LogBridgeContextDataInjector.class.getName())) {
            try {
                return Loader.newCheckedInstanceOf(configured, ContextDataInjector.class);
            } catch (ReflectiveOperationException | ClassCastException _) {
                StatusLogger.getLogger().warn("Could not create the configured Log4j context data injector delegate");
            }
        }

        // Match Log4j's default selection without using the factory, which would select this injector again.
        var threadContext = ThreadContext.getThreadContextMap();
        if (threadContext == null || threadContext instanceof DefaultThreadContextMap) {
            return new ThreadContextDataInjector.ForDefaultThreadContextMap();
        }
        if (threadContext instanceof CopyOnWrite) {
            return new ThreadContextDataInjector.ForCopyOnWriteThreadContextMap();
        }
        return new ThreadContextDataInjector.ForGarbageFreeThreadContextMap();
    }

    private static StringMap copyForCapture(ReadOnlyStringMap data) {
        var result = ContextDataFactory.createContextData(data.size() + 1);
        result.putAll(data);
        return result;
    }

    private static void capture(StringMap data, Context context) {
        data.putValue(carrierKey(data), context == ROOT.delegate ? ROOT : new CapturedContext(context));
    }

    private static String carrierKey(ReadOnlyStringMap data) {
        String key = OTEL_CONTEXT;
        for (int i = 1; data.containsKey(key) && !(data.getValue(key) instanceof CapturedContext); i++) {
            key = OTEL_CONTEXT + "." + i;
        }
        return key;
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
