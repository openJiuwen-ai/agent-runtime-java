/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.util.Optional;

/**
 * Persistence boundary for the existing {@code cron_policy} table.
 *
 * @since 0.1.5
 */
public interface CronPolicyRepository {
    /**
     * Reads the single policy row.
     *
     * @return policy when present
     */
    Optional<CronPolicy> find();

    /**
     * Inserts a new policy row.
     *
     * @param maxJobsPerUser limit value
     * @return stored policy
     */
    CronPolicy insert(int maxJobsPerUser);

    /**
     * Updates the existing policy row.
     *
     * @param id row id
     * @param maxJobsPerUser limit value
     * @return stored policy
     */
    CronPolicy update(int id, int maxJobsPerUser);

    /**
     * Deletes all policy rows.
     */
    void delete();
}
