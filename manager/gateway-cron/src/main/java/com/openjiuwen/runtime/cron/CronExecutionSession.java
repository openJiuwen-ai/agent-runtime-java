/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Session opened before executing a cron run.
 *
 * @param sessionId execution session id
 * @param awaitingApproval true when the run is paused for approval
 * @param reusedPendingSession true when a pending session was reused
 * @since 0.1.5
 */
public record CronExecutionSession(String sessionId, boolean awaitingApproval, boolean reusedPendingSession) {
}
