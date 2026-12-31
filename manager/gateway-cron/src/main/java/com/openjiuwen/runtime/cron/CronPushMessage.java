/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Instant;

/**
 * Push payload for one cron run ({@code chat.final} with a {@code cron} block).
 *
 * @param runId run id
 * @param jobId job id
 * @param jobName job name
 * @param tenant tenant identity
 * @param targets delivery channel
 * @param finalText final text, or null when pushing a placeholder
 * @param isPlaceholder true when the result is not ready yet
 * @param isFailed true when execution failed
 * @param pushAt scheduled push time
 * @param sessionId execution session id, nullable for compatibility
 * @param routingSessionId job routing session id (IM binding), nullable
 * @param chatType group/private chat type, nullable
 * @param appId application id, nullable
 * @param wakeAt scheduled wake time, nullable
 * @param timezone job timezone, nullable
 * @param mode execution mode, nullable
 * @param isManuallyTriggered whether started by run_now
 * @param status explicit run status ({@code succeeded}/{@code skipped}/{@code failed}), nullable
 * @since 0.1.5
 */
public record CronPushMessage(
        String runId,
        String jobId,
        String jobName,
        CronTenantIdentity tenant,
        String targets,
        String finalText,
        boolean isPlaceholder,
        boolean isFailed,
        Instant pushAt,
        String sessionId,
        String routingSessionId,
        String chatType,
        String appId,
        Instant wakeAt,
        String timezone,
        String mode,
        boolean isManuallyTriggered,
        String status) {

    /**
     * Returns whether the result is a placeholder.
     *
     * @return true when the result is not ready yet
     */
    public boolean placeholder() {
        return isPlaceholder;
    }

    /**
     * Returns whether execution failed.
     *
     * @return true when execution failed
     */
    public boolean failed() {
        return isFailed;
    }

    /**
     * Returns whether the run was started by run_now.
     *
     * @return true for manual runs
     */
    public boolean manuallyTriggered() {
        return isManuallyTriggered;
    }

    /**
     * Backward-compatible constructor without explicit status.
     *
     * @param runId run id
     * @param jobId job id
     * @param jobName job name
     * @param tenant tenant identity
     * @param targets delivery channel
     * @param finalText final text
     * @param isPlaceholder placeholder flag
     * @param isFailed failed flag
     * @param pushAt push time
     * @param sessionId execution session id
     * @param routingSessionId routing session id
     * @param chatType chat type
     * @param appId app id
     * @param wakeAt wake time
     * @param timezone timezone
     * @param mode execution mode
     * @param isManuallyTriggered manual flag
     */
    public CronPushMessage(String runId, String jobId, String jobName, CronTenantIdentity tenant, String targets,
            String finalText, boolean isPlaceholder, boolean isFailed, Instant pushAt, String sessionId,
            String routingSessionId, String chatType, String appId, Instant wakeAt, String timezone,
            String mode, boolean isManuallyTriggered) {
        this(runId, jobId, jobName, tenant, targets, finalText, isPlaceholder, isFailed, pushAt, sessionId,
                routingSessionId, chatType, appId, wakeAt, timezone, mode, isManuallyTriggered, null);
    }

    /**
     * Backward-compatible constructor without mode and manual flag.
     *
     * @param runId run id
     * @param jobId job id
     * @param jobName job name
     * @param tenant tenant identity
     * @param targets delivery channel
     * @param finalText final text
     * @param isPlaceholder placeholder flag
     * @param isFailed failed flag
     * @param pushAt push time
     * @param sessionId execution session id
     * @param routingSessionId job routing session id
     * @param chatType chat type
     * @param appId app id
     * @param wakeAt wake time
     * @param timezone timezone
     */
    public CronPushMessage(String runId, String jobId, String jobName, CronTenantIdentity tenant, String targets,
            String finalText, boolean isPlaceholder, boolean isFailed, Instant pushAt, String sessionId,
            String routingSessionId, String chatType, String appId, Instant wakeAt, String timezone) {
        this(runId, jobId, jobName, tenant, targets, finalText, isPlaceholder, isFailed, pushAt, sessionId,
                routingSessionId, chatType, appId, wakeAt, timezone, null, false, null);
    }

    /**
     * Backward-compatible constructor without execution session id.
     *
     * @param runId run id
     * @param jobId job id
     * @param jobName job name
     * @param tenant tenant identity
     * @param targets targets
     * @param finalText final text
     * @param isPlaceholder placeholder flag
     * @param isFailed failed flag
     * @param pushAt push time
     */
    public CronPushMessage(String runId, String jobId, String jobName, CronTenantIdentity tenant, String targets,
            String finalText, boolean isPlaceholder, boolean isFailed, Instant pushAt) {
        this(runId, jobId, jobName, tenant, targets, finalText, isPlaceholder, isFailed, pushAt, null,
                null, null, null, null, null, null, false, null);
    }

    /**
     * Backward-compatible constructor with execution session id only.
     *
     * @param runId run id
     * @param jobId job id
     * @param jobName job name
     * @param tenant tenant identity
     * @param targets targets
     * @param finalText final text
     * @param isPlaceholder placeholder flag
     * @param isFailed failed flag
     * @param pushAt push time
     * @param sessionId execution session id
     */
    public CronPushMessage(String runId, String jobId, String jobName, CronTenantIdentity tenant, String targets,
            String finalText, boolean isPlaceholder, boolean isFailed, Instant pushAt, String sessionId) {
        this(runId, jobId, jobName, tenant, targets, finalText, isPlaceholder, isFailed, pushAt, sessionId,
                null, null, null, null, null, null, false, null);
    }
}
