/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/schemas/quota_schemas.py (class {@code TeamQuotaPolicyUpsertBody}).
 *
 * <p>Upsert body for a team quota policy. Unknown keys are rejected ({@code extra="forbid"}).
 *
 * @param policyId policy id (max 64 chars)
 * @param policyName policy name (default {@code team-quota}, max 128 chars)
 * @param policyDesc description (max 512 chars)
 * @param matchExpr free-form match expression
 * @param priority priority (default 0, 0..INT32_MAX)
 * @param maxTeamsPerUser max teams per user (default 5, 1..1000)
 * @param maxTeammatesPerTeam max teammates per team (default 5, 1..1000)
 * @param maxTeamsPerOrg max teams per organization (default 0, 0..1000)
 * @param enabled enabled flag (default true)
 * @since 2026-12-18
 */
public record TeamQuotaPolicyUpsertBody(
    @Size(max = 64) String policyId,
    @Size(max = 128) @JsonDeserialize(using = RejectExplicitNull.class) String policyName,
    @Size(max = 512) String policyDesc,
    Object matchExpr,
    @Min(0) @Max(CommonSchemas.INT32_MAX) @JsonDeserialize(using = RejectExplicitNull.class) Integer priority,
    @Min(1) @Max(1000) @JsonDeserialize(using = RejectExplicitNull.class) Integer maxTeamsPerUser,
    @Min(1) @Max(1000) @JsonDeserialize(using = RejectExplicitNull.class) Integer maxTeammatesPerTeam,
    @Min(0) @Max(1000) @JsonDeserialize(using = RejectExplicitNull.class) Integer maxTeamsPerOrg,
    @JsonDeserialize(using = RejectExplicitNull.class) Boolean enabled) {

    /** Applies the Python defaults for omitted values. */
    public TeamQuotaPolicyUpsertBody {
        policyName = policyName == null ? "team-quota" : policyName;
        priority = priority == null ? 0 : priority;
        maxTeamsPerUser = maxTeamsPerUser == null ? 5 : maxTeamsPerUser;
        maxTeammatesPerTeam = maxTeammatesPerTeam == null ? 5 : maxTeammatesPerTeam;
        maxTeamsPerOrg = maxTeamsPerOrg == null ? 0 : maxTeamsPerOrg;
        enabled = enabled == null ? Boolean.TRUE : enabled;
    }

    @JsonAnySetter
    void rejectExtra(String name, Object value) {
        throw new IllegalArgumentException("Extra inputs are not permitted: " + name);
    }
}
