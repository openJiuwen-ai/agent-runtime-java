/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Optional;

/**
 * Port of the module-level functions of foundation/audit/emitter.py. Audit events are written
 * through the in-process provider when one exists, otherwise they are dropped. The write-out end
 * is no longer driven by the Manager {@code body.otel} / {@link AuditLogConfig#otel()}; the OTLP
 * endpoint and switch come from the deployment environment and the provider is installed by
 * {@link Provider#installLogProviderFromEnv(String)}.
 *
 * @since 2026-12-18
 */
public final class Emitter {
    private Emitter() {
    }

    /**
     * Adds the {@code jiuwenclaw-} prefix to a service name unless already present.
     *
     * @param service local service name, may be {@code null}
     * @return the resolved name, empty when blank (Python {@code None})
     */
    public static Optional<String> resolveServiceName(String service) {
        if (service == null || service.isEmpty()) {
            return Optional.empty();
        }
        String name = service.strip();
        if (name.isEmpty()) {
            return Optional.empty();
        }
        if (name.startsWith(Constants.SERVICE_NAME_PREFIX)) {
            return Optional.of(name);
        }
        return Optional.of(Constants.SERVICE_NAME_PREFIX + name);
    }

    /**
     * Assembles the write-out end. {@code otel} and {@code service} are kept for signature
     * compatibility only and no longer build an OTLP exporter: the override wins, otherwise a
     * {@link SharedProviderEmitter} is returned (a no-op while no provider exists).
     *
     * @param otel ignored
     * @param service ignored
     * @param override emitter to use, may be {@code null}
     * @return the emitter
     */
    public static AuditEmitter buildEmitter(OtelConfig otel, String service, AuditEmitter override) {
        if (override != null) {
            return override;
        }
        return new SharedProviderEmitter();
    }

    /**
     * Same as {@code buildEmitter(otel, null, null)}.
     *
     * @param otel ignored
     * @return a {@link SharedProviderEmitter}
     */
    public static AuditEmitter buildEmitter(OtelConfig otel) {
        return buildEmitter(otel, null, null);
    }
}
