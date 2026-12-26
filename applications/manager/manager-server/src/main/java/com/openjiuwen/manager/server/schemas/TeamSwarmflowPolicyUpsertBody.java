/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/schemas/quota_schemas.py (class {@code TeamSwarmflowPolicyUpsertBody}).
 *
 * <p>Team swarmflow policy: the swarmflow payload reuses the key whitelist validation of the expert package
 * template ({@link SwarmflowConfig}). Unknown keys are rejected ({@code extra="forbid"}).
 *
 * @param policyId policy id (max 64 chars)
 * @param policyName policy name (default {@code team-swarmflow}, max 128 chars)
 * @param policyDesc description (max 512 chars)
 * @param matchExpr free-form match expression
 * @param priority priority (default 0, 0..INT32_MAX)
 * @param swarmflow swarmflow configuration
 * @param enabled enabled flag (default true)
 * @since 2026-12-18
 */
public record TeamSwarmflowPolicyUpsertBody(
    @Size(max = 64) String policyId,
    @Size(max = 128) @JsonDeserialize(using = RejectExplicitNull.class) String policyName,
    @Size(max = 512) String policyDesc,
    Object matchExpr,
    @Min(0) @Max(CommonSchemas.INT32_MAX) @JsonDeserialize(using = RejectExplicitNull.class) Integer priority,
    @Valid SwarmflowConfig swarmflow,
    @JsonDeserialize(using = RejectExplicitNull.class) Boolean enabled) {

    /** Applies the Python defaults for omitted values. */
    public TeamSwarmflowPolicyUpsertBody {
        policyName = policyName == null ? "team-swarmflow" : policyName;
        priority = priority == null ? 0 : priority;
        enabled = enabled == null ? Boolean.TRUE : enabled;
    }

    @JsonAnySetter
    void rejectExtra(String name, Object value) {
        throw new IllegalArgumentException("Extra inputs are not permitted: " + name);
    }
}
