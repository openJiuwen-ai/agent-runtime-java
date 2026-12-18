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
 * Port of manager_server/schemas/instance_resource_schemas.py (class {@code CreateInstanceServiceResourceBody}).
 *
 * <p>Adds a service resource on an instance; {@code resource_id} may be chosen by the caller, otherwise it is
 * generated.
 *
 * @param refTemplateId referenced template id (required, 1..100 chars)
 * @param matchExprs match scopes (required, at least one)
 * @param resourceName resource name (required, 1..128 chars)
 * @param resourceDesc description (max 512 chars)
 * @param resourceId optional custom id (blank means generated; else {@code [A-Za-z0-9_-]{1,100}})
 * @param priority same meaning as Runtime {@code scope.index} / {@code match_index}: smaller wins; must fit INT32
 *     (default 0)
 * @param enabled enabled flag (default true)
 * @param expiresAt expiry time
 * @param data free-form data
 * @since 2026-12-18
 */
public record CreateInstanceServiceResourceBody(
    @NotNull @Size(min = 1, max = 100) String refTemplateId,
    @NotNull @Size(min = 1) List<Object> matchExprs,
    @NotNull @Size(min = 1, max = 128) String resourceName,
    @Size(max = 512) String resourceDesc,
    String resourceId,
    @Min(CommonSchemas.INT32_MIN) @Max(CommonSchemas.INT32_MAX) @JsonDeserialize(using = RejectExplicitNull.class)
        Long priority,
    @JsonDeserialize(using = RejectExplicitNull.class) Boolean enabled,
    @JsonDeserialize(using = CommonSchemas.LenientDateTimeDeserializer.class) OffsetDateTime expiresAt,
    Map<String, Object> data) {

    /** Runs the Python before-validators and applies defaults. */
    public CreateInstanceServiceResourceBody {
        matchExprs = InstanceResourceSchemas.validateMatchExprs(matchExprs);
        resourceId = InstanceResourceSchemas.normalizeResourceId(resourceId);
        priority = priority == null ? Long.valueOf(0L) : priority;
        enabled = enabled == null ? Boolean.TRUE : enabled;
    }
}
