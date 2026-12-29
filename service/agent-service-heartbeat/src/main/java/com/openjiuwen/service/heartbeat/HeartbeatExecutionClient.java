/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

/**
 * SPI binding the heartbeat scheduler to the AgentServer session runtime.
 *
 * @since 0.1.6
 */
public interface HeartbeatExecutionClient {
    /**
     * Returns whether the session currently has active work.
     *
     * @param sessionId session id
     * @return true when busy
     */
    boolean isSessionBusy(String sessionId);

    /**
     * Dispatches one heartbeat run into the existing session.
     *
     * @param request execution request
     * @param callback completion callback
     */
    void dispatch(HeartbeatExecutionRequest request, HeartbeatExecutionCallback callback);

    /**
     * Attempts to cancel an active heartbeat run.
     *
     * @param runId run id
     * @return true when cancellation was accepted
     */
    boolean cancel(String runId);
}
