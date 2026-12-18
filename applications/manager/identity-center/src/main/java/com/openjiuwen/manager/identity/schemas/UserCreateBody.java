/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.manager.identity.infrastructure.Utils;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code UserCreateBody}.
 *
 * @param userId optional user id ([A-Za-z0-9_-], at most 64 characters)
 * @param displayName display name, 1..128 characters (required)
 * @param isAdmin administrator flag (Python default False)
 * @param username login name; used as user_id when user_id is not given, hence the same rule as user_id
 * @param password password, 1..256 characters (required)
 * @since 2026-12-18
 */
public record UserCreateBody(
        @Size(max = Utils.IDENTITY_ID_MAX_LENGTH) @Pattern(regexp = Utils.IDENTITY_ID_PATTERN_STR) String userId,
        @NotNull @Size(min = 1, max = 128) String displayName,
        @JsonProperty("is_admin") boolean isAdmin,
        @NotNull @Size(min = 1, max = Utils.IDENTITY_ID_MAX_LENGTH) @Pattern(regexp = Utils.IDENTITY_ID_PATTERN_STR)
        String username,
        @NotNull @Size(min = 1, max = 256) String password) {
    @Override
    public String toString() {
        return "UserCreateBody[userId=" + userId + ", displayName=" + displayName + ", isAdmin=" + isAdmin
                + ", username=" + username + "]";
    }
}
