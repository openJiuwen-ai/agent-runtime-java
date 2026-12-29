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
 * Port of manager_server/schemas/quota_schemas.py (class {@code WorkspaceQuotaUsageListQuery}).
 *
 * <p>Management usage query. The Gateway cache is synced first, then the Manager table is queried.
 *
 * @param userId user id filter (max 64 chars)
 * @param groupId group id filter (max 64 chars)
 * @param botId bot id filter (max 64 chars)
 * @param search fuzzy search on user_id / group_id / bot_id (max 256 chars)
 * @param status status filter: ok / warn / block
 * @param page page number (default 1, &gt;= 1)
 * @param pageSize page size (default 20, 1..100)
 * @since 2026-12-18
 */
public record WorkspaceQuotaUsageListQuery(
    @BindParam("user_id") @Size(max = 64) String userId,
    @BindParam("group_id") @Size(max = 64) String groupId,
    @BindParam("bot_id") @Size(max = 64) String botId,
    @Size(max = 256) String search,
    String status,
    @Min(1) Integer page,
    @BindParam("page_size") @Min(1) @Max(100) Integer pageSize) {

    /** Applies the Python defaults for omitted values. */
    public WorkspaceQuotaUsageListQuery {
        page = page == null ? 1 : page;
        pageSize = pageSize == null ? 20 : pageSize;
    }
}
