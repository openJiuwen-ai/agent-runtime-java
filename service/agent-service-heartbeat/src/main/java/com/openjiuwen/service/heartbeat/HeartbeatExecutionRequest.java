/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

/**
 * Execution request for one heartbeat run dispatched to the session runtime.
 *
 * @param runId heartbeat run id
 * @param jobId heartbeat job id
 * @param channelId target channel id
 * @param sessionId target session id
 * @param prompt follow-up prompt
 * @param trigger scheduler or run_now
 * @param isReschedule whether run_now should reschedule the next run
 * @param timeoutSeconds execution timeout
 * @since 0.1.6
 */
public record HeartbeatExecutionRequest(
        String runId,
        String jobId,
        String channelId,
        String sessionId,
        String prompt,
        String trigger,
        boolean isReschedule,
        double timeoutSeconds) {
}
