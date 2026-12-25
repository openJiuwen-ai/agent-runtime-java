/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Default project gate that allows every project (enterprise pods can override
 * it with a project state adapter).
 *
 * @since 0.1.6
 */
public class AllowAllCronProjectGate implements CronProjectGate {
    @Override
    public boolean isAllowed(String projectId, CronTenantIdentity identity) {
        return true;
    }
}
