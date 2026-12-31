/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.goal;

import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.SessionKey;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Where the goal contexts and the session records are kept.
 *
 * <p>The goal service owns the rules; this interface only says how contexts are stored. A store
 * may keep them in memory or write them somewhere that survives a restart.
 *
 * @since 0.1.6
 */
public interface GoalStore {
    /**
     * Stores a goal context, replacing the stored copy.
     *
     * @param goal the context to store
     */
    void save(GoalContext goal);

    /**
     * Returns a goal context.
     *
     * @param goalId goal identifier
     * @return the context, or {@code null} when none is stored
     */
    GoalContext find(String goalId);

    /**
     * Returns every stored goal context, oldest first.
     *
     * @return the contexts
     */
    List<GoalContext> all();

    /**
     * Stores the record of a session.
     *
     * @param key session the record belongs to
     * @param values the record
     */
    void saveSession(SessionKey key, Map<String, Object> values);

    /**
     * Returns the record of a session.
     *
     * @param key session the record belongs to
     * @return the record, or {@code null} when none is stored
     */
    Map<String, Object> findSession(SessionKey key);

    /**
     * Atomically replace a session from its current snapshot. Shared backends must use a transaction or CAS.
     *
     * @param key session scope to update
     * @param update function computing the updated session data
     */
    default void updateSession(SessionKey key, UnaryOperator<Map<String, Object>> update) {
        synchronized (this) {
            Map<String, Object> current = findSession(key);
            saveSession(key, update.apply(current == null ? Map.of() : Map.copyOf(current)));
        }
    }
}
