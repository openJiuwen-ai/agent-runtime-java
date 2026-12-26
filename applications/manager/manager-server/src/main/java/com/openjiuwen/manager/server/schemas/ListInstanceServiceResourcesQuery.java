/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.BindParam;

/**
 * Port of manager_server/schemas/instance_resource_schemas.py (class {@code ListInstanceServiceResourcesQuery}).
 *
 * <p>List query parameters for instance service resources (sorting and filtering done by the backend).
 *
 * @param page page number (default 1, &gt;= 1)
 * @param pageSize page size (default 20, 1..200)
 * @param search search text (max 256 chars)
 * @param enabled enabled filter
 * @param sortBy sort field: resource_id, resource_name, template_name, priority, granted_by, expires_at, enabled, updated_at
 * @param sortOrder sort direction: asc, desc
 * @since 2026-12-18
 */
public record ListInstanceServiceResourcesQuery(
    @Min(1) Integer page,
    @BindParam("page_size") @Min(1) @Max(200) Integer pageSize,
    @Size(max = 256) String search,
    Boolean enabled,
    @BindParam("sort_by") String sortBy,
    @BindParam("sort_order") String sortOrder) {

    /** Applies the Python defaults for omitted values. */
    public ListInstanceServiceResourcesQuery {
        page = page == null ? 1 : page;
        pageSize = pageSize == null ? 20 : pageSize;
    }
}
