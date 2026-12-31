/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

/**
 * Completion callback for one heartbeat execution.
 *
 * @since 0.1.6
 */
public interface HeartbeatExecutionCallback {
    /**
     * Called when the execution finishes.
     *
     * @param runId run id
     * @param outcome succeeded, failed, cancelled or skipped
     * @param error optional error text
     */
    void onFinished(String runId, String outcome, String error);
}
