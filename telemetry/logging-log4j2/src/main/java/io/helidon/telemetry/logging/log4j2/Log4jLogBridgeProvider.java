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

import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.Api;
import io.helidon.logging.common.spi.LoggingProvider;
import io.helidon.logging.log4j.Log4jProvider;
import io.helidon.telemetry.logging.LogBridge;
import io.helidon.telemetry.logging.LogBridgeContext;
import io.helidon.telemetry.logging.spi.LogBridgeProvider;

import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.instrumentation.log4j.appender.v2_17.OpenTelemetryAppender;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.Property;

/**
 * Creates a deployment-owned Log4j 2 appender using the selected SDK.
 */
@Api.Internal
public final class Log4jLogBridgeProvider implements LogBridgeProvider {
    /**
     * Service-loader constructor.
     */
    public Log4jLogBridgeProvider() {
    }

    @Override
    public boolean supports(LoggingProvider provider) {
        return Objects.requireNonNull(provider, "provider") instanceof Log4jProvider
                && LogManager.getContext(Thread.currentThread().getContextClassLoader(), false) instanceof LoggerContext;
    }

    @Override
    public LogBridge create(LogBridgeContext context) {
        Objects.requireNonNull(context, "context");
        if (!(LogManager.getContext(Thread.currentThread().getContextClassLoader(), false) instanceof LoggerContext logging)) {
            throw new IllegalStateException("Log4j logging adapter requires an active Log4j Core logger context");
        }
        return new Registration(logging, context);
    }

    private static final class Registration implements LogBridge, PropertyChangeListener {
        private final ReentrantLock lock = new ReentrantLock();
        private final LoggerContext logging;
        private final LogBridgeContext context;
        private final String appenderName = "helidon-otel-logging-" + UUID.randomUUID();
        private final OpenTelemetryAppender delegate;
        // Guarded by lock. Each configuration owns its native hook. The registration owns the shared delegate.
        private final Map<Configuration, AbstractAppender> appenders = new IdentityHashMap<>();
        private final ConcurrentMap<String, Logger> loggers = new ConcurrentHashMap<>();
        private State state = State.NEW;

        private Registration(LoggerContext logging, LogBridgeContext context) {
            this.logging = logging;
            this.context = context;
            delegate = OpenTelemetryAppender.builder()
                    .setName(appenderName + "-otel")
                    .setOpenTelemetry(context.telemetry())
                    .build();
        }

        @Override
        public void start() {
            boolean changed;
            boolean started = false;
            try {
                lock.lock();
                try {
                    if (state != State.NEW) {
                        throw new IllegalStateException("Logging bridge startup requires the new state");
                    }
                    state = State.STARTING;
                    started = true;
                    delegate.start();
                    logging.addPropertyChangeListener(this);
                    changed = attach();
                    state = State.ACTIVE;
                } finally {
                    lock.unlock();
                }
                if (changed) {
                    // Native notifications can enter other registrations. Never hold our lock here.
                    logging.updateLoggers();
                }
            } catch (RuntimeException | Error failure) {
                lock.lock();
                try {
                    if (started && (state == State.STARTING || state == State.ACTIVE)) {
                        state = State.STOPPING;
                    }
                } finally {
                    lock.unlock();
                }
                throw failure;
            }
        }

        @Override
        public boolean active() {
            lock.lock();
            try {
                return state == State.ACTIVE;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void stop() {
            boolean notify;
            lock.lock();
            try {
                if (state == State.STOPPED || state == State.CLOSED) {
                    return;
                }
                state = State.STOPPING;
                logging.removePropertyChangeListener(this);
                notify = !appenders.isEmpty();
                appenders.forEach(Registration::detach);
            } finally {
                lock.unlock();
            }
            // Keep STOPPING if notification fails so cleanup retries also retry native notification.
            if (notify) {
                logging.updateLoggers();
            }
            lock.lock();
            try {
                if (state == State.STOPPING) {
                    state = State.STOPPED;
                }
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            stop();
            lock.lock();
            try {
                if (state == State.CLOSED) {
                    return;
                }
                appenders.forEach((configuration, appender) -> {
                    configuration.getAppenders().remove(appenderName, appender);
                    appender.stop();
                });
                delegate.stop();
                appenders.clear();
                state = State.CLOSED;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void propertyChange(PropertyChangeEvent event) {
            if (LoggerContext.PROPERTY_CONFIG.equals(event.getPropertyName())) {
                try {
                    boolean changed;
                    lock.lock();
                    try {
                        changed = attach();
                    } finally {
                        lock.unlock();
                    }
                    if (changed) {
                        logging.updateLoggers();
                    }
                } catch (RuntimeException | Error failure) {
                    lock.lock();
                    try {
                        if (state == State.STARTING || state == State.ACTIVE) {
                            state = State.STOPPING;
                        }
                    } finally {
                        lock.unlock();
                    }
                    throw failure;
                }
            }
        }

        private static void detach(Configuration configuration, AbstractAppender appender) {
            String name = appender.getName();
            if (configuration.getRootLogger().getAppenders().get(name) == appender) {
                configuration.getRootLogger().removeAppender(name);
            }
        }

        private static Severity severity(Level level) {
            return switch (level.getStandardLevel()) {
            case FATAL -> Severity.FATAL;
            case ERROR -> Severity.ERROR;
            case WARN -> Severity.WARN;
            case INFO -> Severity.INFO;
            case DEBUG -> Severity.DEBUG;
            case TRACE, ALL -> Severity.TRACE;
            case OFF -> Severity.UNDEFINED_SEVERITY_NUMBER;
            };
        }

        // Caller holds the registration lock. Native listener notification belongs outside that lock.
        private boolean attach() {
            if (state != State.STARTING && state != State.ACTIVE) {
                return false;
            }
            var configuration = logging.getConfiguration();
            removeStoppedConfigurations(configuration);

            var appender = appenders.computeIfAbsent(configuration, _ -> createAppender());
            var root = configuration.getRootLogger();
            var attached = root.getAppenders().get(appenderName);
            if (attached != null && (attached != appender || appender.isStarted())) {
                return false;
            }
            if (!appender.isStarted()) {
                appender.start();
            }
            configuration.addAppender(appender);
            root.addAppender(appender, null, null);
            return true;
        }

        private void removeStoppedConfigurations(Configuration current) {
            // Log4j notifies us again after stopping the previous configuration. Until then its root
            // must retain its own appender so queued AsyncLoggerConfig events can still reach it.
            appenders.entrySet().removeIf(entry -> {
                var configuration = entry.getKey();
                if (configuration == current || !configuration.isStopped()) {
                    return false;
                }
                var appender = entry.getValue();
                detach(configuration, appender);
                configuration.getAppenders().remove(appenderName, appender);
                return true;
            });
        }

        private AbstractAppender createAppender() {
            return new AbstractAppender(appenderName, null, null, true, Property.EMPTY_ARRAY) {
                @Override
                public void append(LogEvent event) {
                    String loggerName = event.getLoggerName() == null ? "" : event.getLoggerName();
                    var producer = LogBridgeContextDataInjector.context(event);
                    context.publish(loggerName, producer, () -> {
                        var logger = loggers.computeIfAbsent(loggerName.isEmpty() ? "ROOT" : loggerName,
                                                            context.telemetry().getLogsBridge()::get);
                        if (logger.isEnabled(severity(event.getLevel()), producer)) {
                            delegate.append(LogBridgeContextDataInjector.forOpenTelemetry(event));
                        }
                    });
                }
            };
        }

        private enum State {
            NEW,
            STARTING,
            ACTIVE,
            STOPPING,
            STOPPED,
            CLOSED
        }
    }
}
