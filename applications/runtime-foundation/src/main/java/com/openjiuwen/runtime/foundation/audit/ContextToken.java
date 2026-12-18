/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Java counterpart of Python {@code contextvars.Token}: remembers the value a context variable had
 * before {@code set}, so {@code reset} can restore it. A token can be used only once.
 *
 * @since 2026-12-18
 */
public final class ContextToken {
    private final AuditContextVar var;

    private final String oldValue;

    private boolean used;

    ContextToken(AuditContextVar var, String oldValue) {
        this.var = var;
        this.oldValue = oldValue;
    }

    AuditContextVar var() {
        return var;
    }

    String oldValue() {
        return oldValue;
    }

    synchronized void markUsed() {
        if (used) {
            throw new IllegalStateException("<Token var=" + var.name() + "> has already been used once");
        }
        used = true;
    }
}
