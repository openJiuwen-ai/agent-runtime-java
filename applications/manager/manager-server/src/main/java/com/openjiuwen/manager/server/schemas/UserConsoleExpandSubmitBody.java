/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/schemas/approval_schemas.py (UserConsoleExpandSubmitBody).
 *
 * <p>User-side quota expansion request; the quota snapshot is resolved server-side by the Manager.
 *
 * @param clusterId cluster id, 1..64 chars
 * @param groupId group id, at most 64 chars (default empty)
 * @param botId bot id, 1..64 chars
 * @param requestedLimitBytes requested limit in bytes, &gt;= 1
 * @param reason request reason, 1..1024 chars
 * @param usedBytes currently used bytes, &gt;= 0, optional
 * @param approverId designated approver: must hold approval:act and must not be the applicant
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record UserConsoleExpandSubmitBody(
    @NotNull @Size(min = 1, max = 64) String clusterId,
    @Size(max = 64) @JsonDeserialize(using = RejectExplicitNull.class) String groupId,
    @NotNull @Size(min = 1, max = 64) String botId,
    @NotNull @Min(1) Long requestedLimitBytes,
    @NotNull @Size(min = 1, max = 1024) String reason,
    @Min(0) Long usedBytes,
    @NotNull @Size(min = 1, max = 64) String approverId) {

    /**
     * Applies the pydantic default of {@code group_id}.
     */
    public UserConsoleExpandSubmitBody {
        if (groupId == null) {
            groupId = "";
        }
    }
}
