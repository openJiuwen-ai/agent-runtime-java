/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.GoalSessionIds;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.Trigger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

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
    /** Key of the shared part of the session a goal refers to, in the request metadata of the goal's first run. */
    public static final String KEY_SHARED_PART = "runtime.sharedPart";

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
     * @param remoteResults results of remote operations, keyed by tool call identifier; empty
     *     when the input delivers none
     * @param runId identifier of the run that is started
     * @param sharedPartOf supplies the initial shared context for a goal
     * @return the request
     */
    static ServeRequest forInput(GoalRecord record, InboundMessage input, RemoteCoordinator.Results remoteResults,
            String runId, Function<GoalRecord, Optional<Map<String, Object>>> sharedPartOf) {
        ServeRequest request = new ServeRequest();
        // A goal works in a session of its own, so that goals never mix what they keep.
        request.setConversationId(record.hasGoal() ? GoalSessionIds.ofGoal(record.sessionId(), record.goalId())
                : record.sessionId());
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
        if (!remoteResults.text().isEmpty()) {
            metadata.put(KEY_REMOTE_RESULTS, Map.copyOf(remoteResults.text()));
        }
        if (!remoteResults.responseMetadata().isEmpty()) {
            request.setRemoteResponseMetadata(new LinkedHashMap<>(remoteResults.responseMetadata()));
        }
        if (input.trigger() == Trigger.CONTROL) {
            metadata.put(KEY_CONTROL, String.valueOf(input.metadata().get(KEY_CONTROL)));
        }
        if (!record.isSharedPartHanded() && record.hasGoal() && sharedPartOf != null) {
            // The goal refers to the shared part of the session as it was when the goal was
            // created. It is handed over once, with the first run.
            sharedPartOf.apply(record).ifPresent(sharedPart -> {
                metadata.put(KEY_SHARED_PART, sharedPart);
                record.setSharedPartHanded(true);
            });
        }
        Map<String, Object> message = input.content().isEmpty() ? null : userMessage(input);
        if (message != null && DefaultRuntimeEngine.INPUT_KIND_MODIFICATION.equals(metadata.get(
                DefaultRuntimeEngine.KEY_INPUT_KIND)) && message.get("content") instanceof String text
                && metadata.get(DefaultRuntimeEngine.KEY_MODIFIED_DESCRIPTION) instanceof String changed
                && !changed.isBlank()) {
            // The input changes what the goal is about. The agent receives what the goal is about
            // now, as it was described from the words of the user; the words themselves stay
            // available to the agent under the key of the input text.
            metadata.put(DefaultRuntimeEngine.KEY_INPUT_TEXT, text);
            message.put("content", changed);
        }
        request.setMetadata(metadata);
        if (message != null) {
            // A remote result carries the input it answers, so that the agent still knows what
            // the user asked for.
            request.setMessages(List.of(message));
        } else {
            request.setMessages(new ArrayList<>());
        }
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
