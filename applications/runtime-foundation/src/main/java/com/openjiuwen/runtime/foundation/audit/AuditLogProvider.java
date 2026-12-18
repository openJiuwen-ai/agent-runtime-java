/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Map;

/**
 * Java stand-in for the process-wide OpenTelemetry SDK {@code LoggerProvider} that
 * foundation/audit/emitter.py and provider.py use: something that ships audit log records under
 * the logger name {@link Constants#OTEL_LOGGER_NAME}.
 *
 * @since 2026-12-18
 */
public interface AuditLogProvider {
    /**
     * Emits one record.
     *
     * @param severityText upper-case severity text
     * @param severityNumber OTEL severity number (DEBUG=5, INFO=9, WARN=13, ERROR=17, FATAL=21)
     * @param body record body
     * @param attributes record attributes
     */
    void emit(String severityText, int severityNumber, String body, Map<String, String> attributes);

    /**
     * Flushes and closes the provider.
     */
    void shutdown();
}
