/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Port of foundation/security/models.py {@code EncAlgorithm}.
 *
 * <p>Envelope key-agreement algorithms.
 *
 * @since 2026-12-18
 */
public enum EncAlgorithm {
    /** X25519. */
    X25519("X25519");

    private final String value;

    EncAlgorithm(String value) {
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
     * Python {@code EncAlgorithm(value)}.
     *
     * @param value wire value
     * @return constant
     * @throws IllegalArgumentException (Python {@code ValueError}) for unknown values
     */
    public static EncAlgorithm fromValue(String value) {
        for (EncAlgorithm item : values()) {
            if (item.value.equals(value)) {
                return item;
            }
        }
        throw new IllegalArgumentException("'" + value + "' is not a valid EncAlgorithm");
    }
}
