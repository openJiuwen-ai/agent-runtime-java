/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/schemas/quota_schemas.py (class {@code WorkspaceQuotaPolicyCreateBody}).
 *
 * <p>Create body for a workspace quota policy. Unknown keys are rejected ({@code extra="forbid"}).
 *
 * @param policyName policy name (required, 1..128 chars)
 * @param policyDesc description (max 512 chars)
 * @param matchExpr free-form match expression
 * @param priority priority (default 0). Admin policies must be &gt;= 0; the negative range is reserved for system
 *     writes such as approvals (which do not go through this body)
 * @param limitBytes quota in bytes (required, -1..QUOTA_MAX_BYTES; same upper bound as the frontend constant)
 * @param softPercent soft threshold percent (default 80, 0..100)
 * @param hardPercent hard threshold percent (default 100, 0..100)
 * @param sourceOrderNum source order number (max 64 chars)
 * @since 2026-12-18
 */
public record WorkspaceQuotaPolicyCreateBody(
    @NotNull @Size(min = 1, max = 128) String policyName,
    @Size(max = 512) String policyDesc,
    Object matchExpr,
    @Min(0) @Max(CommonSchemas.INT32_MAX) @JsonDeserialize(using = RejectExplicitNull.class) Integer priority,
    // Out-of-range values still surface as a 422 validation error (the frontend localizes by error type).
    @NotNull @Min(-1) @Max(CommonSchemas.QUOTA_MAX_BYTES) Long limitBytes,
    @Min(0) @Max(100) @JsonDeserialize(using = RejectExplicitNull.class) Integer softPercent,
    @Min(0) @Max(100) @JsonDeserialize(using = RejectExplicitNull.class) Integer hardPercent,
    @Size(max = 64) String sourceOrderNum) {

    /** Applies the Python defaults for omitted values. */
    public WorkspaceQuotaPolicyCreateBody {
        priority = priority == null ? 0 : priority;
        softPercent = softPercent == null ? 80 : softPercent;
        hardPercent = hardPercent == null ? 100 : hardPercent;
    }

    @JsonAnySetter
    void rejectExtra(String name, Object value) {
        throw new IllegalArgumentException("Extra inputs are not permitted: " + name);
    }
}
