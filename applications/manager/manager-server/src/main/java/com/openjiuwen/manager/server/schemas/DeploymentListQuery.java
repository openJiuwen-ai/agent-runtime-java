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
 * Port of manager_server/schemas/deployment_schemas.py (class {@code DeploymentListQuery}).
 *
 * <p>Deployment task list query.
 *
 * @param page page number (default 1, &gt;= 1)
 * @param pageSize page size (default 20, 1..200)
 * @param status status filter
 * @param namespace namespace filter
 * @param search fuzzy search on task id / namespace / instance name / status (max 256 chars)
 * @since 2026-12-18
 */
public record DeploymentListQuery(
    @Min(1) Integer page,
    @BindParam("page_size") @Min(1) @Max(200) Integer pageSize,
    String status,
    String namespace,
    @Size(max = 256) String search) {

    /** Applies the Python defaults for omitted values. */
    public DeploymentListQuery {
        page = page == null ? 1 : page;
        pageSize = pageSize == null ? 20 : pageSize;
    }
}
