/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Field checks shared by the federation domain records (pydantic {@code Field(min_length=1)}).
 *
 * @since 2026-12-18
 */
final class FederationModels {
    private FederationModels() {
    }

    /**
     * Rejects {@code null} or empty values like pydantic rejects a missing or too short string.
     */
    static String requireText(String model, String field, String value) {
        if (value == null) {
            throw new IllegalArgumentException("1 validation error for " + model + "\n" + field + "\n  Field required");
        }
        if (value.isEmpty()) {
            throw new IllegalArgumentException("1 validation error for " + model + "\n" + field
                + "\n  String should have at least 1 character");
        }
        return value;
    }
}
