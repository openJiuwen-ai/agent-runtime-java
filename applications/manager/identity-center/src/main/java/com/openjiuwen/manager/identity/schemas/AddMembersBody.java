/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code AddMembersBody}.
 *
 * <p>Adds users to an organization in batch from the organization side (idempotent).
 *
 * @param userIds user ids (Python default empty list)
 * @since 2026-12-18
 */
public record AddMembersBody(List<String> userIds) {
    /**
     * Canonical constructor; applies the empty-list default.
     *
     * @param userIds user ids or null
     */
    public AddMembersBody {
        userIds = userIds == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(userIds));
    }
}
