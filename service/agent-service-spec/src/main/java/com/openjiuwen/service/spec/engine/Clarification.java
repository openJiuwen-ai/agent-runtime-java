/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.List;

/**
 * A question to the user because the agent could not tell which goal an input belongs to.
 *
 * @param question what to ask the user
 * @param goals the goals the input may belong to, each with its identifier and description
 * @since 0.1.6
 */
public record Clarification(String question, List<Choice> goals) {
    /** A goal the user may choose. */
    public record Choice(String goalId, String description) {
    }

    public Clarification {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question is required");
        }
        goals = goals == null ? List.of() : List.copyOf(goals);
    }
}
