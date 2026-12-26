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
 * Port of manager_server/schemas/quota_schemas.py (class {@code WorkspaceQuotaPolicyListQuery}).
 *
 * <p>List query for workspace quota policies.
 *
 * @param policyId exact policy id filter
 * @param enabled enabled filter
 * @param search searches policy id, name, description, match scope, source, source order number, priority, quota
 *     and thresholds (max 256 chars)
 * @param sortBy sort field: policy_name, policy_desc, priority, match_expr, limit_bytes, soft_percent, hard_percent,
 *     source, source_order_num, updated_at. Defaults to priority ascending
 * @param sortOrder sort direction: asc, desc
 * @param page page number (default 1, &gt;= 1)
 * @param pageSize page size (default 20, 1..200)
 * @since 2026-12-18
 */
public record WorkspaceQuotaPolicyListQuery(
    @BindParam("policy_id") String policyId,
    Boolean enabled,
    @Size(max = 256) String search,
    @BindParam("sort_by") String sortBy,
    @BindParam("sort_order") String sortOrder,
    @Min(1) Integer page,
    @BindParam("page_size") @Min(1) @Max(200) Integer pageSize) {

    /** Applies the Python defaults for omitted values. */
    public WorkspaceQuotaPolicyListQuery {
        page = page == null ? 1 : page;
        pageSize = pageSize == null ? 20 : pageSize;
    }
}
