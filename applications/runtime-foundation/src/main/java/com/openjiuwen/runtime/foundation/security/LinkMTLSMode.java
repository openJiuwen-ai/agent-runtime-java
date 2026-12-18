/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Port of foundation/security/link_mtls_config.py {@code LinkMTLSMode}.
 *
 * @since 2026-12-18
 */
public enum LinkMTLSMode {
    /** No link mTLS. */
    OFF("off"),
    /** Validate and log, never reject. */
    OBSERVE("observe"),
    /** Reject anything that does not validate. */
    ENFORCE("enforce");

    private final String value;

    LinkMTLSMode(String value) {
        this.value = value;
    }

    /**
     * Wire value.
     *
     * @return lower-case value
     */
    @JsonValue
    public String value() {
        return value;
    }

    /**
     * Python {@code LinkMTLSMode(value)}.
     *
     * @param value wire value
     * @return mode
     * @throws IllegalArgumentException (Python {@code ValueError}) for unknown values
     */
    public static LinkMTLSMode fromValue(String value) {
        for (LinkMTLSMode mode : values()) {
            if (mode.value.equals(value)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("'" + value + "' is not a valid LinkMTLSMode");
    }
}
