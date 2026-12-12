/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * A request to call a remote capability on behalf of a goal or a run.
 *
 * <p>The runtime assigns the operation identifier and records what the operation belongs to, so
 * that a result that arrives later can be routed back.
 *
 * @param goalId goal on whose behalf the capability is called; {@code null} for a run without a
 *     goal
 * @param runId run that asked for the call
 * @param operationId identifier the runtime assigned to the operation
 * @param capability name of the remote capability as registered in the deployment
 * @param payload request content for the remote capability
 * @param subject identity on whose behalf the capability is called
 * @since 0.1.6
 */
public record RemoteCall(String goalId, String runId, String operationId, String capability, Object payload,
        TrustedSubject subject) {

    public RemoteCall {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId is required");
        }
        if (operationId == null || operationId.isBlank()) {
            throw new IllegalArgumentException("operationId is required");
        }
        if (capability == null || capability.isBlank()) {
            throw new IllegalArgumentException("capability is required");
        }
        if (subject == null) {
            throw new IllegalArgumentException("subject is required");
        }
    }
}
