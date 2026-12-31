/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import com.openjiuwen.service.spec.dto.ServeRequest;

import java.util.List;
import java.util.Map;

/**
 * What an agent is given to decide whether an input starts a new goal or belongs to an existing
 * one.
 *
 * @param input the input
 * @param history the recent history of the session, oldest first
 * @param openGoals the goals of the session that are not closed
 * @param shared what the agents of the session wrote into the part of the context the session
 *     shares, by name; for example a service an answer suggested. Empty when nothing was written.
 * @since 0.1.6
 */
public record InputContext(ServeRequest input, List<SessionEntry> history, List<GoalView> openGoals,
        Map<String, Object> shared) {

    public InputContext {
        if (input == null) {
            throw new IllegalArgumentException("input is required");
        }
        history = history == null ? List.of() : List.copyOf(history);
        openGoals = openGoals == null ? List.of() : List.copyOf(openGoals);
        shared = shared == null ? Map.of() : Map.copyOf(shared);
    }

    /**
     * Creates the context without what the agents wrote into the shared part of the session.
     *
     * @param input the input
     * @param history the recent history of the session, oldest first
     * @param openGoals the goals of the session that are not closed
     */
    public InputContext(ServeRequest input, List<SessionEntry> history, List<GoalView> openGoals) {
        this(input, history, openGoals, Map.of());
    }
}
