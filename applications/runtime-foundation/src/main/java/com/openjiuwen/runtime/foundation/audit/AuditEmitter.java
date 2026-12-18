/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Map;

/**
 * Port of foundation/audit/emitter.py (AuditEmitter protocol): the write-out end of audit events.
 *
 * @since 2026-12-18
 */
public interface AuditEmitter {
    /**
     * Emits one audit record.
     *
     * @param severity severity text (DEBUG/INFO/WARN/ERROR/FATAL)
     * @param body record body
     * @param attributes record attributes
     */
    void emit(String severity, String body, Map<String, String> attributes);

    /**
     * Releases resources owned by this emitter.
     */
    void shutdown();
}
