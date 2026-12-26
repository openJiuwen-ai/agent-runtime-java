/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Port of identity_center/schemas/auth_schemas.py {@code UserOut}.
 *
 * <p>Current user as returned by {@code /me}.
 *
 * @param userId user id
 * @param displayName display name or null
 * @param isAdmin administrator flag (Python default False)
 * @param status user status or null
 * @param groups organization ids (Python default empty list)
 * @since 2026-12-18
 */
public record UserOut(
        String userId,
        String displayName,
        @JsonProperty("is_admin") boolean isAdmin,
        String status,
        List<String> groups) {
    /**
     * Canonical constructor; applies the empty-list default of {@code groups}.
     *
     * @param userId user id
     * @param displayName display name
     * @param isAdmin admin flag
     * @param status status
     * @param groups groups or null
     */
    public UserOut {
        groups = groups == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(groups));
    }
}
