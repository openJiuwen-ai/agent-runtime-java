/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * A request of an agent to call a remote capability.
 *
 * <p>The agent hands it to the runtime engine through {@link GoalRunObserver#remoteCall(RemoteCallRequest)}
 * instead of calling the remote capability itself. The engine makes the call and gives the result back
 * to the agent with the next run of the goal, under {@link #toolCallId()}.
 *
 * @param toolCallId identifier of the tool call the agent stopped at; the result is keyed by it
 * @param capability identifier of the remote capability
 * @param request what to send to the capability: the tool name, the content and the context
 * @since 0.1.6
 */
public record RemoteCallRequest(String toolCallId, String capability, Object request) {
    public RemoteCallRequest {
        if (toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("toolCallId is required");
        }
        if (capability == null || capability.isBlank()) {
            throw new IllegalArgumentException("capability is required");
        }
    }
}
