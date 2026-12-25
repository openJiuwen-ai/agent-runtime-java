/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Instant;

/**
 * Row of the existing {@code cron_policy} table.
 *
 * @param id row id
 * @param maxJobsPerUser maximum simultaneously active jobs per user; 0 disables enabling
 * @param createdAt creation time
 * @param updatedAt update time
 * @since 0.1.5
 */
public record CronPolicy(Integer id, int maxJobsPerUser, Instant createdAt, Instant updatedAt) {
    /** Default per-user active job limit matching Python. */
    public static final int DEFAULT_MAX_JOBS_PER_USER = 5;
}
