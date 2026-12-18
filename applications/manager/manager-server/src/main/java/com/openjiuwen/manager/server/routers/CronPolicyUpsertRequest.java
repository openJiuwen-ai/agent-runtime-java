/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Request body of {@code PUT /api/v1/instances/{cluster_id}/cron-policy} (Python class
 * {@code CronPolicyUpsertRequest}). The value is held as a {@code Long} so that values above
 * {@code INT32_MAX} are reported as a range violation instead of a JSON parse error.
 *
 * @param maxJobsPerUser maximum number of scheduled jobs per user, 0 to {@code INT32_MAX}
 * @since 2026-12-18
 */
public record CronPolicyUpsertRequest(
        @NotNull @Min(0) @Max(CronPolicyUpsertRequest.INT32_MAX) Long maxJobsPerUser) {

    /**
     * Same value as {@code INT32_MAX} in manager_server/schemas/common_schemas.py.
     */
    public static final long INT32_MAX = 2_147_483_647L;
}
