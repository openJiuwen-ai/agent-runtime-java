/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

/**
 * Thread-local replacement of one Python {@code ContextVar[str | None]} of
 * foundation/audit/context.py. Spring MVC runs one request per thread, which matches the Python
 * per-task isolation for request handling.
 *
 * @since 2026-12-18
 */
final class AuditContextVar {
    private final String name;

    private final ThreadLocal<String> value = new ThreadLocal<>();

    AuditContextVar(String name) {
        this.name = name;
    }

    String name() {
        return name;
    }

    String get() {
        return value.get();
    }

    ContextToken set(String newValue) {
        ContextToken token = new ContextToken(this, value.get());
        if (newValue == null) {
            value.remove();
        } else {
            value.set(newValue);
        }
        return token;
    }

    void reset(ContextToken token) {
        if (token.var() != this) {
            throw new IllegalArgumentException("<Token var=" + token.var().name() + "> was created by a different "
                + "ContextVar");
        }
        token.markUsed();
        if (token.oldValue() == null) {
            value.remove();
        } else {
            value.set(token.oldValue());
        }
    }
}
