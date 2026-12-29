/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Map;

/**
 * Creates the {@link AuditLogProvider} installed by {@link Provider#installLogProviderFromEnv(String)}
 * (the Python code builds an OTLP/HTTP {@code OTLPLogExporter} + {@code BatchLogRecordProcessor} +
 * {@code LoggerProvider} with resource {@code service.name}).
 *
 * @since 2026-12-18
 */
@FunctionalInterface
public interface AuditLogProviderFactory {
    /**
     * Creates the provider.
     *
     * @param endpoint OTLP/HTTP logs endpoint
     * @param headers exporter headers, empty when none
     * @param serviceName resolved {@code service.name} resource attribute
     * @return the provider
     */
    AuditLogProvider create(String endpoint, Map<String, String> headers, String serviceName);
}
