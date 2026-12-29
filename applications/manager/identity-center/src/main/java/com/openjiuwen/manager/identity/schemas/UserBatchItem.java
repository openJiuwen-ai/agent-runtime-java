/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.manager.identity.infrastructure.Utils;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code UserBatchItem}.
 *
 * <p>One row of a batch user creation (one Excel/CSV row). The character set is validated by
 * {@code UserService.create}, so errors can be reported per row instead of rejecting the whole request with 422.
 *
 * @param username login name, 1..64 characters (required)
 * @param password password, 1..256 characters (required)
 * @param displayName display name (at most 128 characters); empty falls back to username
 * @param isAdmin administrator flag (Python default False)
 * @param orgs organization ids or names; invalid ones are ignored automatically (no organization)
 * @since 2026-12-18
 */
public record UserBatchItem(
        @NotNull @Size(min = 1, max = Utils.IDENTITY_ID_MAX_LENGTH) String username,
        @NotNull @Size(min = 1, max = 256) String password,
        @Size(max = 128) String displayName,
        @JsonProperty("is_admin") boolean isAdmin,
        List<String> orgs) {
    /**
     * Canonical constructor; applies the empty-list default of {@code orgs}.
     *
     * @param username username
     * @param password password
     * @param displayName display name
     * @param isAdmin admin flag
     * @param orgs orgs or null
     */
    public UserBatchItem {
        orgs = orgs == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(orgs));
    }

    @Override
    public String toString() {
        return "UserBatchItem[username=" + username + ", displayName=" + displayName + ", isAdmin=" + isAdmin
                + ", orgs=" + orgs + "]";
    }
}
