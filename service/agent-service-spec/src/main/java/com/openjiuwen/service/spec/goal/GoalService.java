/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.util.List;
import java.util.function.Predicate;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Manages the contexts of goals.
 *
 * <p>The context of a goal has two writers, each for its own part:
 *
 * <ul>
 *   <li>The runtime engine records whether the goal waits, and why: the state {@code WAITING}
 *       with its reason, and the return to {@code ACTIVE} when what it waited for arrived.</li>
 *   <li>The agent that works on the goal records everything else, by reading the context, changing
 *       it, and handing it back with {@link #commit(GoalContext)}: the description, the plans, the
 *       facts, and putting the goal aside or closing it.</li>
 * </ul>
 *
 * <p>The service checks the structure and each change of state, keeps the record of state changes,
 * and answers queries from the operations plane. The state and its reason are one change: a commit
 * that changes the reason while the state stays {@code WAITING} is recorded like any other.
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
     * <p>Keep the revision returned by read. A stale snapshot must be reread and the change
     * reconsidered. Never repeat an external action when retrying a rejected state change.
     *
     * @param context the context as the agent changed it
     * @return the stored context
     * @throws GoalNotFoundException when the goal does not exist
     * @throws GoalValidationException when the structure is invalid or the change of state is not
     *     allowed. The stored context is left unchanged
     */
    GoalContext commit(GoalContext context);

    /**
     * Subscribe to committed state or reason changes in goal order. Return the unsubscribe action.
     * The observer must not block or modify the snapshot. Services without notifications
     * are reconciled at run boundaries and may omit intermediate transitions.
     *
     * @param observer receives each committed change
     * @return action that removes the observer
     */
    default Runnable observeState(Consumer<GoalContext> observer) {
        return () -> { };
    }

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
     * Apply visibility before projection and pagination. Stores without scoped reads fail closed.
     *
     * @param query filters for selecting goals
     * @param visible predicate restricting the caller's view
     * @return summaries of the visible matching goals
     */
    default List<GoalSummary> query(GoalQuery query, Predicate<GoalContext> visible) {
        throw new UnsupportedOperationException("scoped goal queries are unavailable");
    }

    /**
     * Apply the same visibility rule before every count and aggregate.
     *
     * @param query filters for selecting goals
     * @param visible predicate restricting the caller's view
     * @return statistics over the visible matching goals
     */
    default GoalStatistics statistics(GoalQuery query, Predicate<GoalContext> visible) {
        throw new UnsupportedOperationException("scoped goal statistics are unavailable");
    }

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
     * Returns the part of the context that all goals of the session share.
     *
     * <p>A goal refers to the shared part as it was when the goal was created: see
     * {@link GoalContext#getSharedBaseline()}. The conversation the goal refers to ends at its
     * baseline.
     *
     * <p>The record of the session is turned into a {@link SessionContext}. The runtime engine
     * writes the inputs of the user, the goals of the session and the conversation; agents may
     * add what they learned under names that do not start with {@code runtime.}.
     *
     * @param key session the context belongs to
     * @return the shared part of the context; empty when nothing was written
     */
    default SessionContext readSharedContext(SessionKey key) {
        return SessionContext.of(readSessionRecord(key));
    }

    /**
     * Returns the part of the context that all goals of the session of a goal share.
     *
     * <p>This is how the agent of a goal reads the context of the session it works in, next to
     * what the goal keeps for itself through {@link #readData(String, String)}.
     *
     * @param goalId goal identifier
     * @return the shared part of the context of the session of the goal
     * @throws GoalNotFoundException when the goal does not exist
     */
    default SessionContext readSharedContext(String goalId) {
        return readSharedContext(read(goalId).sessionKey());
    }

    /**
     * Apply agent fields to the owning session without reconstructing its identity.
     *
     * @param goalId identifier of the goal
     * @param fields agent-owned fields to merge
     */
    default void writeSharedContext(String goalId, Map<String, Object> fields) {
        if (fields.keySet().stream().anyMatch(name -> name.startsWith(SessionContext.RUNTIME_PREFIX))) {
            throw new IllegalArgumentException("runtime fields are reserved");
        }
        writeSessionRecord(read(goalId).sessionKey(), fields);
    }

    /**
     * Derive a field patch from an immutable snapshot, atomically with all session writes.
     * The function must not perform I/O or call back into the service. Null values remove fields.
     * Shared stores must override this process-local fallback and serialize updates in the store.
     *
     * @param key session scope
     * @param patch computes changed fields from the current record
     */
    default void updateSessionRecord(SessionKey key, UnaryOperator<Map<String, Object>> patch) {
        synchronized (this) {
            writeSessionRecord(key, patch.apply(readSessionRecord(key)));
        }
    }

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
