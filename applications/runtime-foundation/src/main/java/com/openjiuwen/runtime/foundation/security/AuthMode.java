/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Port of foundation/security/link_auth.py {@code AuthMode}.
 *
 * <p>Link-auth switch {@code CLAW_LINK_AUTH_MODE}: off (default), observe (verify and log, never
 * reject), enforce (reject on failure).
 *
 * @since 2026-12-18
 */
public enum AuthMode {
    /** No authentication (default). */
    OFF("off"),
    /** Verify and log, but allow. */
    OBSERVE("observe"),
    /** Reject on any failure. */
    ENFORCE("enforce");

    private final String value;

    AuthMode(String value) {
        this.value = value;
    }

    /**
     * Wire value (Python {@code .value}).
     *
     * @return value
     */
    @JsonValue
    public String value() {
        return value;
    }

    /**
     * Python {@code AuthMode(value)}.
     *
     * @param value wire value
     * @return constant
     * @throws IllegalArgumentException (Python {@code ValueError}) for unknown values
     */
    public static AuthMode fromValue(String value) {
        for (AuthMode item : values()) {
            if (item.value.equals(value)) {
                return item;
            }
        }
        throw new IllegalArgumentException("'" + value + "' is not a valid AuthMode");
    }
}
