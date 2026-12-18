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
 * Port of manager_server/schemas/instance_schemas.py (InstanceListQuery).
 *
 * @param page page number, &gt;= 1 (default 1)
 * @param pageSize page size, 1..200 (default 20)
 * @param gatewayStatus filter by Gateway status
 * @param runtimeStatus filter by Runtime status
 * @param search fuzzy search on instance name, instance ID, namespace, Gateway/Runtime status (at most 256)
 * @param sortBy sort field: cluster_name, gateway_status, gateway_last_alive, runtime_status, runtime_last_alive,
 *     namespace, updated_at
 * @param sortOrder sort direction: asc, desc
 * @since 2026-12-18
 */
public record InstanceListQuery(
    @Min(1) Integer page,
    @BindParam("page_size") @Min(1) @Max(200) Integer pageSize,
    @BindParam("gateway_status") String gatewayStatus,
    @BindParam("runtime_status") String runtimeStatus,
    @Size(max = 256) String search,
    @BindParam("sort_by") String sortBy,
    @BindParam("sort_order") String sortOrder) {

    /**
     * Applies the pydantic defaults.
     */
    public InstanceListQuery {
        if (page == null) {
            page = 1;
        }
        if (pageSize == null) {
            pageSize = 20;
        }
    }
}
