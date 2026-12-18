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
package io.helidon.telemetry.logging.jul;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.ErrorManager;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

import io.helidon.telemetry.logging.LogBridgeContext;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;

/**
 * Bridges JUL records without forwarding OpenTelemetry's own exporter diagnostics back to its SDK.
 */
final class TelemetryLogHandler extends Handler {
    private static final AttributeKey<String> LOGGER_NAME = AttributeKey.stringKey("log.logger");

    private final LogBridgeContext context;
    private final ConcurrentMap<String, Logger> loggers = new ConcurrentHashMap<>();
    private final SimpleFormatter formatter = new SimpleFormatter();

    TelemetryLogHandler(LogBridgeContext context) {
        this.context = context;
        setLevel(Level.ALL);
    }

    @Override
    public void publish(LogRecord record) {
        try {
            if (!isLoggable(record)) {
                return;
            }
            String name = record.getLoggerName();
            context.publish(name == null ? "" : name, () -> {
                String scope = name == null || name.isEmpty() ? "io.helidon.telemetry.logging" : name;
                var logger = loggers.computeIfAbsent(scope, context.telemetry().getLogsBridge()::get);
                Severity severity = severity(record.getLevel());
                if (logger.isEnabled(severity)) {
                    emit(logger, record, severity);
                }
            });
        } catch (RuntimeException failure) {
            // Use JUL's non-logging error channel so subsequent native handlers still receive this record.
            reportError("OpenTelemetry log publication failed", failure, ErrorManager.WRITE_FAILURE);
        }
    }

    @Override
    public void flush() {
        // The SDK owns flushing and export scheduling.
    }

    @Override
    public void close() {
        // The caller detaches this handler before shutting down the SDK.
    }

    private static Severity severity(Level level) {
        int value = level.intValue();
        if (value >= Level.SEVERE.intValue()) {
            return Severity.ERROR;
        }
        if (value >= Level.WARNING.intValue()) {
            return Severity.WARN;
        }
        if (value >= Level.INFO.intValue()) {
            return Severity.INFO;
        }
        if (value >= Level.CONFIG.intValue()) {
            return Severity.DEBUG3;
        }
        if (value >= Level.FINE.intValue()) {
            return Severity.DEBUG2;
        }
        return value >= Level.FINER.intValue() ? Severity.DEBUG : Severity.TRACE;
    }

    private void emit(Logger logger, LogRecord record, Severity severity) {
        var builder = logger.logRecordBuilder()
                .setTimestamp(record.getInstant())
                .setObservedTimestamp(System.currentTimeMillis(), TimeUnit.MILLISECONDS)
                .setSeverity(severity)
                .setSeverityText(record.getLevel().getName());
        String message = formatter.formatMessage(record);
        if (message != null) {
            builder.setBody(message);
        }
        if (record.getLoggerName() != null) {
            builder.setAttribute(LOGGER_NAME, record.getLoggerName());
        }
        if (record.getThrown() != null) {
            builder.setException(record.getThrown());
        }
        builder.emit();
    }
}
