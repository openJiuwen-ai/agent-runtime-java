/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.goal;

import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.SessionKey;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Keeps goal contexts in the memory of the process. Nothing survives a restart.
 *
 * @since 0.1.6
 */
public final class InMemoryGoalStore implements GoalStore {
    private final ConcurrentMap<String, GoalContext> goals = new ConcurrentHashMap<>();
    private final ConcurrentMap<SessionKey, Map<String, Object>> sessions = new ConcurrentHashMap<>();

    @Override
    public void save(GoalContext goal) {
        goals.put(goal.getGoalId(), goal);
    }

    @Override
    public GoalContext find(String goalId) {
        return goals.get(goalId);
    }

    @Override
    public List<GoalContext> all() {
        List<GoalContext> all = new ArrayList<>(goals.values());
        all.sort(Comparator.comparing(GoalContext::getCreatedAt));
        return all;
    }

    @Override
    public void saveSession(SessionKey key, Map<String, Object> values) {
        sessions.put(key, values);
    }

    @Override
    public Map<String, Object> findSession(SessionKey key) {
        return sessions.get(key);
    }

    @Override
    public void updateSession(SessionKey key, UnaryOperator<Map<String, Object>> update) {
        sessions.compute(key, (ignored, current) -> update.apply(current == null ? Map.of() : current));
    }
}
