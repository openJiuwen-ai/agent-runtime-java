/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import com.openjiuwen.manager.identity.infrastructure.Utils;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code OrgCreateBody}.
 *
 * @param groupId optional organization id ([A-Za-z0-9_-], at most 64 characters); generated when absent
 * @param displayName display name, 1..128 characters (required)
 * @since 2026-12-18
 */
public record OrgCreateBody(
        @Size(max = Utils.IDENTITY_ID_MAX_LENGTH) @Pattern(regexp = Utils.IDENTITY_ID_PATTERN_STR) String groupId,
        @NotNull @Size(min = 1, max = 128) String displayName) {
}
