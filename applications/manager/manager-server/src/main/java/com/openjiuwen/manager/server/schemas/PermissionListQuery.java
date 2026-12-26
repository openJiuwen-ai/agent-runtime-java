/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/schemas/authz_schemas.py (PermissionListQuery).
 *
 * @param enabled filter by enabled flag
 * @param scope admin or user
 * @param search search permission ID, name, description (at most 256 chars)
 * @since 2026-12-18
 */
public record PermissionListQuery(
    Boolean enabled,
    @Pattern(regexp = "admin|user") String scope,
    @Size(max = 256) String search) {
}
