/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Resolves and validates a cron job model name for a tenant identity.
 *
 * <p>Mirrors Python {@code resolve_enterprise_cron_model}: the enterprise pod
 * can plug in the enterprise model catalog; empty input returns {@code null}.</p>
 *
 * @since 0.1.6
 */
public interface CronModelResolver {
    /**
     * Resolves the model alias or id to the canonical stored model name.
     *
     * @param rawModelName caller-supplied model name, may be null/blank
     * @param identity tenant identity
     * @return canonical model name, or null when not specified
     * @throws CronApiException with BAD_REQUEST when the model is unknown
     */
    String resolve(String rawModelName, CronTenantIdentity identity);
}
