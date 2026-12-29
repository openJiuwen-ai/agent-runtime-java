/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * Session opened before executing a cron run.
 *
 * @param sessionId execution session id
 * @param isAwaitingApproval true when the run is paused for approval
 * @param isReusedPendingSession true when a pending session was reused
 * @since 0.1.5
 */
public record CronExecutionSession(String sessionId, boolean isAwaitingApproval, boolean isReusedPendingSession) {
    /**
     * Returns whether the run is paused for approval.
     *
     * @return true when paused for approval
     */
    public boolean awaitingApproval() {
        return isAwaitingApproval;
    }

    /**
     * Returns whether a pending session was reused.
     *
     * @return true when a pending session was reused
     */
    public boolean reusedPendingSession() {
        return isReusedPendingSession;
    }
}
