/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Map;

/**
 * Port of foundation/audit/emitter.py (NoopEmitter): drops every record.
 *
 * @since 2026-12-18
 */
public class NoopEmitter implements AuditEmitter {
    @Override
    public void emit(String severity, String body, Map<String, String> attributes) {
        // Intentionally drops the record.
    }

    @Override
    public void shutdown() {
        // Nothing to release.
    }
}
