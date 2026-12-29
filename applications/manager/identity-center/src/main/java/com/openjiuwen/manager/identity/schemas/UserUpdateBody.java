/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.Size;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code UserUpdateBody}.
 *
 * @param displayName new display name (at most 128 characters), or null to keep
 * @param isAdmin new admin flag, or null to keep
 * @param status new status (at most 16 characters), or null to keep
 * @param password new password (at most 256 characters), or null to keep
 * @since 2026-12-18
 */
public record UserUpdateBody(
        @Size(max = 128) String displayName,
        @JsonProperty("is_admin") Boolean isAdmin,
        @Size(max = 16) String status,
        @Size(max = 256) String password) {
    @Override
    public String toString() {
        return "UserUpdateBody[displayName=" + displayName + ", isAdmin=" + isAdmin + ", status=" + status + "]";
    }
}
