/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.BindParam;

/**
 * Port of manager_server/schemas/authz_schemas.py (RoleListQuery).
 *
 * @param page page number, &gt;= 1 (default 1)
 * @param pageSize page size, 1..200 (default 20)
 * @param enabled filter by enabled flag
 * @param scope admin or user
 * @param search search role ID, name, description (at most 256 chars)
 * @param sortBy sort field: name, description, updated_at, role_id
 * @param sortOrder sort direction: asc, desc
 * @since 2026-12-18
 */
public record RoleListQuery(
    @Min(1) Integer page,
    @BindParam("page_size") @Min(1) @Max(200) Integer pageSize,
    Boolean enabled,
    @Pattern(regexp = "admin|user") String scope,
    @Size(max = 256) String search,
    @BindParam("sort_by") String sortBy,
    @BindParam("sort_order") String sortOrder) {

    /**
     * Applies the pydantic defaults.
     */
    public RoleListQuery {
        if (page == null) {
            page = 1;
        }
        if (pageSize == null) {
            pageSize = 20;
        }
    }
}
