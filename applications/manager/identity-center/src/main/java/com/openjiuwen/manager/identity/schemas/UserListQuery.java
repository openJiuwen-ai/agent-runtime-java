/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.schemas;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.BindParam;

/**
 * Port of identity_center/schemas/iam_schemas.py {@code UserListQuery}.
 *
 * <p>User list query parameters. Bound from the query string with the Python (snake_case) parameter names via
 * {@link BindParam}; use with {@code @Valid @ModelAttribute}.
 *
 * @param page page number, &gt;= 1 (Python default 1)
 * @param pageSize page size, 1..200 (Python default 50)
 * @param search free-text search, at most 256 characters
 * @param status status filter, at most 16 characters
 * @param isAdmin admin flag filter, or null for no filter
 * @param sortBy sort field: user_id, display_name, is_admin, status, created_at, updated_at
 * @param sortOrder sort direction: asc, desc
 * @since 2026-12-18
 */
public record UserListQuery(
        @Min(1) Integer page,
        @BindParam("page_size") @Min(1) @Max(200) Integer pageSize,
        @Size(max = 256) String search,
        @Size(max = 16) String status,
        @BindParam("is_admin") @JsonProperty("is_admin") Boolean isAdmin,
        @BindParam("sort_by") String sortBy,
        @BindParam("sort_order") @Pattern(regexp = "^(asc|desc)$") String sortOrder) {
    /**
     * Canonical constructor; applies the Python defaults of {@code page} and {@code page_size}.
     *
     * @param page page or null for 1
     * @param pageSize page size or null for 50
     * @param search search text
     * @param status status
     * @param isAdmin admin filter
     * @param sortBy sort field
     * @param sortOrder sort direction
     */
    public UserListQuery {
        if (page == null) {
            page = 1;
        }
        if (pageSize == null) {
            pageSize = 50;
        }
    }
}
