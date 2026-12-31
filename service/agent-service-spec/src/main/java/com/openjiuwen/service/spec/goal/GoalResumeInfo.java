/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the agent needs to resume a goal that is waiting.
 *
 * @param pendingTodoId todo that waits; {@code null} when no todo does
 * @param pendingInteractionId interaction that has no answer yet; {@code null} when none
 * @param operationId remote operation the goal waits for; {@code null} when none
 * @param continuation key that tells the agent which part of its logic to continue
 * @param answers answers the user has already given, keyed by interaction identifier
 * @since 0.1.6
 */
public record GoalResumeInfo(String pendingTodoId, String pendingInteractionId, String operationId,
        String continuation, Map<String, Object> answers) {

    /**
     * Resume information for goals with no pending operation.
     */
    public static final GoalResumeInfo NONE = new GoalResumeInfo(null, null, null, null, null);

    /**
     * Resume information for a goal that waits for nothing.
     *
     * @return resume information with no pending operation
     */
    public static GoalResumeInfo none() {
        return NONE;
    }

    public GoalResumeInfo {
        answers = answers == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(answers));
    }

    /**
     * Whether the goal waits for anything.
     *
     * @return {@code true} when a todo, an interaction or an operation is pending
     */
    public boolean isPending() {
        return pendingTodoId != null || pendingInteractionId != null || operationId != null;
    }
}
