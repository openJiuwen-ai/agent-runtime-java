/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Process-local bridge between request metadata and the model-call rails.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-server} module, {@code server/agent/prompt}
 * package. The protocol layer stores one context per conversation before the execution starts;
 * {@link RuntimePromptRail} reads it on the model-call thread.
 *
 * @since 2026-12-21
 */
public final class RuntimePromptContextRegistry {
    private static final String TEAM_CONVERSATION_MARKER = "-team-";

    private static final Map<String, RuntimePromptContext> CONTEXTS = new ConcurrentHashMap<>();

    private RuntimePromptContextRegistry() {
    }

    /**
     * Store or replace the latest non-secret runtime context of a conversation.
     *
     * @param context the context to store; {@code null} is ignored
     */
    public static void put(RuntimePromptContext context) {
        if (context != null) {
            CONTEXTS.put(context.sessionId(), context);
        }
    }

    /**
     * Find the runtime context used by the active model call.
     *
     * @param sessionId the conversation id; {@code null} and blank find nothing
     * @return the context of the conversation, or of its parent conversation
     */
    public static Optional<RuntimePromptContext> get(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String normalized = sessionId.strip();
        RuntimePromptContext exact = CONTEXTS.get(normalized);
        if (exact != null) {
            return Optional.of(exact);
        }
        // A team member runs under <session-id>-team-<member-id>. The browser-facing context belongs to
        // the parent session, so resolve it for every member. This phase has no team mode; the lookup is
        // kept so that a member id never falls back to an "unknown" view.
        return CONTEXTS.entrySet().stream()
                .filter(entry -> normalized.startsWith(entry.getKey() + TEAM_CONVERSATION_MARKER))
                .max((left, right) -> Integer.compare(left.getKey().length(), right.getKey().length()))
                .map(Map.Entry::getValue);
    }

    /**
     * Remove one conversation.
     *
     * @param sessionId the conversation id; {@code null} is ignored
     */
    public static void remove(String sessionId) {
        if (sessionId != null) {
            CONTEXTS.remove(sessionId.strip());
        }
    }

    /**
     * Remove every conversation, for example when the server shuts down.
     */
    public static void clear() {
        CONTEXTS.clear();
    }
}
