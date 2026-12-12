/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.InboundMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the request the runtime hands to an agent.
 *
 * <p>The request is the existing {@link ServeRequest}, so an agent is called the same way by the
 * runtime engine as it was before. The engine adds what the agent needs to know about the goal
 * and the run in keys that start with {@code runtime.}.
 *
 * @since 0.1.6
 */
final class Requests {

    /** Key of the goal identifier in the request metadata. */
    static final String KEY_GOAL_ID = "runtime.goalId";

    /** Key of the run identifier in the request metadata. */
    static final String KEY_RUN_ID = "runtime.runId";

    /** Key of the trigger type in the request metadata. */
    static final String KEY_TRIGGER = "runtime.trigger";

    /** Key of the session identifier in the request metadata. */
    static final String KEY_CONVERSATION_ID = "runtime.conversationId";

    /** Key of the results of remote operations in the request metadata. */
    static final String KEY_REMOTE_RESULTS = "runtime.remoteToolResults";

    /** Key of a control request in the request metadata. */
    static final String KEY_CONTROL = "runtime.control";

    private Requests() {
    }

    /**
     * Builds a request that lets an agent classify an input before a goal exists for it.
     *
     * @param input the input
     * @return the request, without any key of the runtime
     */
    static ServeRequest forClassification(InboundMessage input) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(input.sessionId());
        request.setUserId(input.subject().userId());
        request.setSpaceId(input.subject().spaceId());
        request.setTenantId(input.subject().tenantId());
        request.setStream(true);
        request.setMetadata(new LinkedHashMap<>(input.metadata()));
        request.setMessages(List.of(userMessage(input)));
        return request;
    }

    /**
     * Builds a request that carries an input to the agent.
     *
     * @param record the goal, or the run without a goal, that receives the input
     * @param input the input
     * @param remoteToolResults results of remote operations, keyed by tool call identifier; empty
     *     when the input delivers none
     * @param control control request carried by the input; {@code null} when there is none
     * @param runId identifier of the run that is started
     * @return the request
     */
    static ServeRequest forInput(GoalRecord record, InboundMessage input, Map<String, String> remoteToolResults,
            String control, String runId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(record.sessionId());
        request.setUserId(record.subject().userId());
        request.setSpaceId(record.subject().spaceId());
        request.setTenantId(record.subject().tenantId());
        request.setStream(true);
        Map<String, Object> metadata = new LinkedHashMap<>(input.metadata());
        if (record.hasGoal()) {
            metadata.put(KEY_GOAL_ID, record.goalId());
        }
        metadata.put(KEY_RUN_ID, runId);
        metadata.put(KEY_TRIGGER, input.trigger().name());
        metadata.put(KEY_CONVERSATION_ID, record.sessionId());
        if (!remoteToolResults.isEmpty()) {
            metadata.put(KEY_REMOTE_RESULTS, Map.copyOf(remoteToolResults));
        }
        if (control != null) {
            metadata.put(KEY_CONTROL, control);
        }
        request.setMetadata(metadata);
        if (!input.content().isEmpty()) {
            // A remote result carries the input it answers, so that the agent still knows what
            // the user asked for.
            request.setMessages(List.of(userMessage(input)));
        } else {
            request.setMessages(new ArrayList<>());
        }
        request.setGoalToken(record.goalToken());
        return request;
    }

    private static Map<String, Object> userMessage(InboundMessage input) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", input.text());
        List<Map<String, Object>> parts = new ArrayList<>();
        for (ContentPart part : input.content()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("kind", part.type());
            entry.putAll(part.content());
            parts.add(entry);
        }
        if (!parts.isEmpty()) {
            message.put("parts", parts);
        }
        return message;
    }
}
