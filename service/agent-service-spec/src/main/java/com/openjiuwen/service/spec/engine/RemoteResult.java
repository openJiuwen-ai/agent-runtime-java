/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Result of a call to a remote capability.
 *
 * @param operationId identifier the runtime assigned to the operation
 * @param outcome outcome of the operation
 * @param result result payload of the operation; {@code null} when there is none yet
 * @param question question the remote capability asks the user; {@code null} when none
 * @since 0.1.6
 */
public record RemoteResult(String operationId, RemoteOutcome outcome, Object result, Object question) {

    public RemoteResult {
        if (operationId == null || operationId.isBlank()) {
            throw new IllegalArgumentException("operationId is required");
        }
        if (outcome == null) {
            throw new IllegalArgumentException("outcome is required");
        }
    }
}
