/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Port of the module-level functions of foundation/audit/config.py (audit log configuration:
 * format / otel / identity; ntp is parsed but reserved).
 *
 * @since 2026-12-18
 */
public final class Config {
    private Config() {
    }

    /**
     * Python {@code default_config(validate=True)}.
     *
     * @return the validated default configuration
     */
    public static AuditLogConfig defaultConfig() {
        return defaultConfig(true);
    }

    /**
     * Python {@code default_config(validate=...)}.
     *
     * @param validate whether to run the pre-check
     * @return the default configuration
     */
    public static AuditLogConfig defaultConfig(boolean validate) {
        AuditLogConfig cfg = new AuditLogConfig();
        if (validate) {
            cfg.validate();
        }
        return cfg;
    }
}
