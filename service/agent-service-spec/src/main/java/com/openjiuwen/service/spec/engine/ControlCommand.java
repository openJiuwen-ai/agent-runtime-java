/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * A command addressed to a goal or a run.
 *
 * @param agentId agent identifier, required
 * @param sessionId session identifier, required
 * @param messageId caller-assigned correlation identifier
 * @param target object the command is addressed to; must name a goal or a run
 * @param action action to perform
 * @param subject verified identity of the caller
 * @since 0.1.6
 */
public record ControlCommand(String agentId, String sessionId, String messageId, Target target,
        ControlAction action, TrustedSubject subject) {

    public ControlCommand {
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("agentId is required");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId is required");
        }
        if (target == null || target.interactionId() != null || target.operationId() != null
                || !validTarget(target, action)) {
            throw new IllegalArgumentException("target is required");
        }
        if (action == null) {
            throw new IllegalArgumentException("action is required");
        }
        if (subject == null) {
            throw new IllegalArgumentException("subject is required");
        }
    }

    private static boolean validTarget(Target target, ControlAction action) {
        if (target.goalId() != null) {
            return target.runId() == null && !target.goalId().isBlank();
        }
        return target.runId() != null && action == ControlAction.CANCEL_RUN && !target.runId().isBlank();
    }
}
