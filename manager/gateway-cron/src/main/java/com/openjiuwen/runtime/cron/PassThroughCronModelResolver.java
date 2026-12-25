/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Default pass-through model resolver; trims the caller value and keeps it.
 *
 * @since 0.1.6
 */
public class PassThroughCronModelResolver implements CronModelResolver {
    @Override
    public String resolve(String rawModelName, CronTenantIdentity identity) {
        if (rawModelName == null) {
            return null;
        }
        String trimmed = rawModelName.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
