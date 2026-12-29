/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Admission gate for a cron job's project binding.
 *
 * <p>Mirrors Python {@code scheduler.project_execution_allowed}: hidden or
 * operation-in-progress projects reject create/list/update/toggle/run paths.</p>
 *
 * @since 0.1.6
 */
public interface CronProjectGate {
    /**
     * Returns whether execution is allowed for the project and tenant.
     *
     * @param projectId resolved project id
     * @param identity tenant identity
     * @return true when allowed
     */
    boolean isAllowed(String projectId, CronTenantIdentity identity);
}
