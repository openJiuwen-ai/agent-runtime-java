/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
    /** Key of the context of an interrupt through which an agent hands a remote call to the engine. */
    public static final String INTERRUPT_KIND_KEY = "_interrupt_kind";

    /** Value of {@link #INTERRUPT_KIND_KEY} for an interrupt that asks the engine to make a remote call. */
    public static final String REMOTE_CALL_KIND = "a2a_delegate";

    /** Keys of the context of the interrupt that tell which step of the plan asked for the call. */
    private static final List<String> PLANNING_KEYS = List.of("todoId", "planRevision", "stage_kind");

    public RemoteCallRequest {
        if (toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("toolCallId is required");
        }
        if (capability == null || capability.isBlank()) {
            throw new IllegalArgumentException("capability is required");
        }
    }

    /**
     * Reads the request of a remote call from an interrupt of an agent.
     *
     * <p>An agent does not call a remote capability itself. It stops the run where the call is to
     * be made and emits an interrupt whose context says so with {@link #INTERRUPT_KIND_KEY} and
     * {@link #REMOTE_CALL_KIND}; the name of the capability is in {@code agentName}. The runtime
     * engine makes the call and hands the result back.
     *
     * @param interrupt the interrupt, with keys of type {@code String}
     * @return the request, or an empty result when the interrupt asks the user to answer instead
     */
    public static Optional<RemoteCallRequest> ofInterrupt(Map<String, Object> interrupt) {
        if (interrupt == null || !(interrupt.get("context") instanceof Map<?, ?> context)) {
            return Optional.empty();
        }
        if (!REMOTE_CALL_KIND.equals(String.valueOf(context.get(INTERRUPT_KIND_KEY)))
                || context.get("agentName") == null || String.valueOf(context.get("agentName")).isBlank()
                || interrupt.get("toolCallId") == null || String.valueOf(interrupt.get("toolCallId")).isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> planning = new LinkedHashMap<>();
        for (String key : PLANNING_KEYS) {
            if (context.get(key) != null) {
                planning.put(key, context.get(key));
            }
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("tool_name", interrupt.get("toolName"));
        request.put("message", interrupt.get("message"));
        request.put("context", planning);
        String callId = String.valueOf(interrupt.get("toolCallId"));
        String capability = String.valueOf(context.get("agentName"));
        return Optional.of(new RemoteCallRequest(callId, capability, request));
    }
}
