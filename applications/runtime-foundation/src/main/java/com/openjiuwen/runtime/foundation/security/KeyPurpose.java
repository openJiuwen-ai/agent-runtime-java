/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Port of foundation/security/models.py {@code KeyPurpose}.
 *
 * <p>Key purpose.
 *
 * @since 2026-12-18
 */
public enum KeyPurpose {
    /** Ed25519 signing/verification. */
    SIGN("sign"),
    /** X25519 envelope encryption/decryption. */
    ENCRYPT("encrypt");

    private final String value;

    KeyPurpose(String value) {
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
     * Python {@code KeyPurpose(value)}.
     *
     * @param value wire value
     * @return constant
     * @throws IllegalArgumentException (Python {@code ValueError}) for unknown values
     */
    public static KeyPurpose fromValue(String value) {
        for (KeyPurpose item : values()) {
            if (item.value.equals(value)) {
                return item;
            }
        }
        throw new IllegalArgumentException("'" + value + "' is not a valid KeyPurpose");
    }
}
