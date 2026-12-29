/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Port of foundation/audit/models.py (AuditSnapshot): configuration captured at one
 * {@code log_audit} call, isolated from in-flight emits.
 *
 * @param format field-list format
 * @param identity deployment identity
 * @param otel OTEL block
 * @param service local service name or {@code null}
 * @param attributeValueMaxLength maximum characters per attribute value
 * @since 2026-12-18
 */
public record AuditSnapshot(
    FormatSpec format,
    RuntimeIdentity identity,
    OtelConfig otel,
    String service,
    int attributeValueMaxLength) {

    /**
     * Builds a snapshot from a configuration.
     *
     * @param config the configuration
     * @return the snapshot
     */
    public static AuditSnapshot fromConfig(AuditLogConfig config) {
        RuntimeIdentityConfig ident = config.identity();
        return new AuditSnapshot(
            config.format(),
            new RuntimeIdentity(ident.dataCenter(), ident.systemCode(), ident.node()),
            config.otel(),
            config.service(),
            config.attributeValueMaxLength());
    }
}
