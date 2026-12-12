/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.util.List;
import java.util.Map;

/**
 * Manages the contexts of goals.
 *
 * <p>The agent that works on a goal is the only writer of the context: it reads the context,
 * changes it, and hands the changed object back with {@link #commit(GoalContext)}. The runtime
 * checks the structure and the state change, keeps the record of state changes, and answers
 * queries from the operations plane.
 *
 * <p>Methods are synchronous and complete without waiting on a network.
 *
 * @since 0.1.6
 */
public interface GoalService {

    /**
     * Creates a goal.
     *
     * @param command what to create
     * @return the created context, with the goal identifier and the creation time set
     */
    GoalContext create(CreateGoal command);

    /**
     * Returns the context of a goal.
     *
     * @param goalId goal identifier
     * @return the context
     * @throws GoalNotFoundException when the goal does not exist
     */
    GoalContext read(String goalId);

    /**
     * Stores the changed context of a goal.
     *
     * <p>The runtime checks the structure and whether the change of state is allowed, adds an
     * entry to the record of state changes when the state changed, and sets the closing time when
     * the goal is closed.
     *
     * @param context the context as the agent changed it
     * @return the stored context
     * @throws GoalNotFoundException when the goal does not exist
     * @throws GoalValidationException when the structure is invalid or the change of state is not
     *     allowed. The stored context is left unchanged
     */
    GoalContext commit(GoalContext context);

    /**
     * Returns the goals that match a filter.
     *
     * @param query the filter
     * @return summaries of the matching goals, oldest first
     */
    List<GoalSummary> query(GoalQuery query);

    /**
     * Returns statistics over the goals that match a filter.
     *
     * @param query the filter
     * @return the statistics
     */
    GoalStatistics statistics(GoalQuery query);

    /**
     * Returns the record of a session.
     *
     * @param key session the record belongs to
     * @return the record; empty when none was written
     */
    Map<String, Object> readSessionRecord(SessionKey key);

    /**
     * Adds entries to the record of a session. Existing entries with the same key are replaced.
     *
     * @param key session the record belongs to
     * @param values entries to add
     */
    void writeSessionRecord(SessionKey key, Map<String, Object> values);

    /**
     * Returns one piece of data the agent keeps for a goal.
     *
     * @param goalId goal identifier
     * @param key name of the data, chosen by the agent
     * @return the data, or {@code null} when the agent kept none under the name
     * @throws GoalNotFoundException when the goal does not exist
     */
    Object readData(String goalId, String key);

    /**
     * Stores one piece of data the agent keeps for a goal, or removes it.
     *
     * <p>The change is made as one step: other data of the goal, and the data of other goals, are
     * not affected. A later run of the goal finds the data under the same name.
     *
     * @param goalId goal identifier
     * @param key name of the data, chosen by the agent
     * @param value the data; {@code null} removes the data stored under the name
     * @throws GoalNotFoundException when the goal does not exist
     */
    void writeData(String goalId, String key, Object value);

    /**
     * Stores several pieces of data the agent keeps for a goal as one step, or removes them.
     *
     * <p>Either all the entries are stored, or none. Other data of the goal, and the data of other
     * goals, are not affected.
     *
     * @param goalId goal identifier
     * @param values the data by name; a {@code null} value removes the data stored under the name
     * @throws GoalNotFoundException when the goal does not exist
     */
    void writeData(String goalId, Map<String, ?> values);
}
