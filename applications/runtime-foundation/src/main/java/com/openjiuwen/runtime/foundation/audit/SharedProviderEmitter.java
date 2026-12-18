/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of foundation/audit/emitter.py (SharedProviderEmitter): emits through the process-wide
 * provider already installed by telemetry (or {@link Provider}); it never builds or owns one.
 *
 * @since 2026-12-18
 */
public class SharedProviderEmitter implements AuditEmitter {
    private static final Logger LOG = LoggerFactory.getLogger(SharedProviderEmitter.class);

    private static final Map<String, Integer> SEVERITY_MAP = Map.of(
        "DEBUG", 5,
        "INFO", 9,
        "WARN", 13,
        "WARNING", 13,
        "ERROR", 17,
        "FATAL", 21);

    private static final int SEVERITY_DEFAULT = 9;

    private static final AtomicBoolean MISSING_PROVIDER_WARNED = new AtomicBoolean(false);

    @Override
    public void emit(String severity, String body, Map<String, String> attributes) {
        Optional<AuditLogProvider> provider = Provider.sdkLoggerProvider();
        if (provider.isEmpty()) {
            if (MISSING_PROVIDER_WARNED.compareAndSet(false, true)) {
                LOG.warn("audit emit skipped: no SDK LoggerProvider (start telemetry / set OTEL_* first)");
            }
            return;
        }
        String upper = severity.toUpperCase(Locale.ROOT);
        int severityNumber = SEVERITY_MAP.getOrDefault(upper, SEVERITY_DEFAULT);
        try {
            provider.get().emit(upper, severityNumber, body, new LinkedHashMap<>(attributes));
        } catch (RuntimeException ex) {
            // Mirrors the Python "except Exception": a broken exporter must never break the caller.
            LOG.warn("audit OTEL emit failed: {}", ex.toString());
        }
    }

    @Override
    public void shutdown() {
        // The provider is installed by Provider.installLogProviderFromEnv; it is not shut down here.
    }

    /**
     * Test helper: re-arms the one-time "no provider" warning.
     */
    static void resetMissingProviderWarning() {
        MISSING_PROVIDER_WARNED.set(false);
    }
}
