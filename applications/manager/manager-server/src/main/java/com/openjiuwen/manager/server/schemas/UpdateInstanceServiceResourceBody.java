/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Port of manager_server/schemas/instance_resource_schemas.py (class {@code UpdateInstanceServiceResourceBody}).
 *
 * <p>Fully overwrites a service resource by {@code resource_id} (may rebind the template, keeps the
 * {@code resource_id}).
 *
 * @param refTemplateId optional: omitted keeps the current binding; a value rebinds and keeps the resource_id
 *     (1..100 chars)
 * @param matchExprs match scopes (required, at least one)
 * @param resourceName resource name (required, 1..128 chars)
 * @param resourceDesc description (max 512 chars)
 * @param priority smaller wins; must fit INT32 (default 0)
 * @param enabled enabled flag (default true)
 * @param expiresAt expiry time
 * @param data free-form data
 * @since 2026-12-18
 */
public record UpdateInstanceServiceResourceBody(
    @Size(min = 1, max = 100) String refTemplateId,
    @NotNull @Size(min = 1) List<Object> matchExprs,
    @NotNull @Size(min = 1, max = 128) String resourceName,
    @Size(max = 512) String resourceDesc,
    @Min(CommonSchemas.INT32_MIN) @Max(CommonSchemas.INT32_MAX) @JsonDeserialize(using = RejectExplicitNull.class)
        Long priority,
    @JsonDeserialize(using = RejectExplicitNull.class) Boolean enabled,
    @JsonDeserialize(using = CommonSchemas.LenientDateTimeDeserializer.class) OffsetDateTime expiresAt,
    Map<String, Object> data) {

    /** Runs the Python before-validators and applies defaults. */
    public UpdateInstanceServiceResourceBody {
        matchExprs = InstanceResourceSchemas.validateMatchExprs(matchExprs);
        priority = priority == null ? Long.valueOf(0L) : priority;
        enabled = enabled == null ? Boolean.TRUE : enabled;
    }
}
