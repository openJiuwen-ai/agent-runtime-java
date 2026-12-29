/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code SetMembershipBody}.
 *
 * <p>Overwrites all organization bindings of one user at once (batch).
 *
 * @param groupIds organization ids (Python default empty list)
 * @since 2026-12-18
 */
public record SetMembershipBody(List<String> groupIds) {
    /**
     * Canonical constructor; applies the empty-list default.
     *
     * @param groupIds group ids or null
     */
    public SetMembershipBody {
        groupIds = groupIds == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(groupIds));
    }
}
