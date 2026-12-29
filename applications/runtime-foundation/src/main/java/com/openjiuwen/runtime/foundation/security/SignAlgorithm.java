/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Port of foundation/security/models.py {@code SignAlgorithm}.
 *
 * <p>Signature algorithms.
 *
 * @since 2026-12-18
 */
public enum SignAlgorithm {
    /** Ed25519. */
    ED25519("Ed25519");

    private final String value;

    SignAlgorithm(String value) {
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
     * Python {@code SignAlgorithm(value)}.
     *
     * @param value wire value
     * @return constant
     * @throws IllegalArgumentException (Python {@code ValueError}) for unknown values
     */
    public static SignAlgorithm fromValue(String value) {
        for (SignAlgorithm item : values()) {
            if (item.value.equals(value)) {
                return item;
            }
        }
        throw new IllegalArgumentException("'" + value + "' is not a valid SignAlgorithm");
    }
}
