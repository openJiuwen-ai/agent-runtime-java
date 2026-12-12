/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.GoalExecutionQuery;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.SessionEntry;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * The goals and sessions the runtime engine knows about.
 *
 * <p>Each session keeps the goals that wait for their turn to run, how many are running, and the
 * recent history of the session. All three are guarded by the session's monitor.
 *
 * @since 0.1.6
 */
final class Registry {

    /** How many entries of the history of a session are kept. */
    static final int HISTORY_LIMIT = 100;

    /** What the engine keeps for one session. */
    static final class Session {
        private final String agentId;
        private final String sessionId;
        private final ArrayDeque<GoalRecord> pending = new ArrayDeque<>();
        private final Deque<SessionEntry> history = new ArrayDeque<>();
        private int running;

        Session(String agentId, String sessionId) {
            this.agentId = agentId;
            this.sessionId = sessionId;
        }

        String agentId() {
            return agentId;
        }

        String sessionId() {
            return sessionId;
        }

        int running() {
            return running;
        }

        /** The goals that wait for their turn. Only to be used while holding the session's monitor. */
        ArrayDeque<GoalRecord> pending() {
            return pending;
        }

        /** The recent history of the session, oldest first. Only to be used while holding the monitor. */
        Deque<SessionEntry> history() {
            return history;
        }

        void enter() {
            running++;
        }

        void leave() {
            running--;
        }

        void remember(SessionEntry entry) {
            history.addLast(entry);
            while (history.size() > HISTORY_LIMIT) {
                history.removeFirst();
            }
        }
    }

    private final ConcurrentMap<String, GoalRecord> goals = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GoalRecord> runsWithoutGoal = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final Clock clock;

    Registry(Clock clock) {
        this.clock = clock;
    }

    /**
     * Records a goal.
     *
     * @param goalId goal identifier
     * @param sessionId session the goal belongs to
     * @param agentId agent that works on the goal
     * @param subject identity on whose behalf the goal runs
     * @return the record
     */
    GoalRecord addGoal(String goalId, String sessionId, String agentId, TrustedSubject subject) {
        GoalRecord record = GoalRecord.forGoal(goalId, sessionId, agentId, subject, clock.instant());
        goals.put(goalId, record);
        return record;
    }

    /**
     * Records a run that has no goal.
     *
     * @param sessionId session the run belongs to
     * @param agentId agent that is called
     * @param subject identity on whose behalf the run is made
     * @return the record
     */
    GoalRecord addRunWithoutGoal(String sessionId, String agentId, TrustedSubject subject) {
        GoalRecord record = GoalRecord.forRun("run-" + UUID.randomUUID(), sessionId, agentId, subject,
                clock.instant());
        runsWithoutGoal.put(record.id(), record);
        return record;
    }

    GoalRecord goal(String goalId) {
        return goals.get(goalId);
    }

    GoalRecord runWithoutGoal(String runId) {
        return runsWithoutGoal.get(runId);
    }

    /**
     * Returns the session of an agent and a session identifier.
     *
     * @param agentId agent identifier
     * @param sessionId session identifier
     * @return the session
     */
    Session session(String agentId, String sessionId) {
        return sessions.computeIfAbsent(agentId + '\n' + sessionId, key -> new Session(agentId, sessionId));
    }

    /**
     * Queues a goal for its turn in the session.
     *
     * @param session the session
     * @param record the goal
     */
    static void queue(Session session, GoalRecord record) {
        synchronized (session) {
            session.pending().addLast(record);
        }
    }

    /**
     * Returns the open goals of a session that run on behalf of a user, oldest first.
     *
     * @param agentId agent identifier
     * @param sessionId session identifier
     * @param userId user identifier
     * @return the open goals
     */
    List<GoalRecord> openGoals(String agentId, String sessionId, String userId) {
        List<GoalRecord> open = new ArrayList<>();
        for (GoalRecord record : goals.values()) {
            boolean sameAgent = agentId.equals(record.agentId());
            boolean sameSession = sessionId.equals(record.sessionId());
            boolean sameUser = userId.equals(record.subject().userId());
            if (sameAgent && sameSession && sameUser && record.isOpen()) {
                open.add(record);
            }
        }
        open.sort((first, second) -> first.firstRunAt().compareTo(second.firstRunAt()));
        return open;
    }

    /**
     * Returns what the engine knows about the goals that match a filter.
     *
     * @param query the filter
     * @return matching goals
     */
    List<GoalExecutionView> query(GoalExecutionQuery query) {
        List<GoalExecutionView> views = new ArrayList<>();
        for (GoalRecord record : goals.values()) {
            boolean byAgent = query.agentId() == null || query.agentId().equals(record.agentId());
            boolean bySession = query.sessionId() == null || query.sessionId().equals(record.sessionId());
            boolean byUser = query.userId() == null || query.userId().equals(record.subject().userId());
            if (byAgent && bySession && byUser) {
                views.add(record.view());
            }
        }
        views.sort((first, second) -> first.firstRunAt().compareTo(second.firstRunAt()));
        return views;
    }

    /**
     * Returns the recent history of a session, oldest first.
     *
     * @param session the session
     * @return the history
     */
    static List<SessionEntry> history(Session session) {
        synchronized (session) {
            return List.copyOf(session.history());
        }
    }

    /**
     * Adds an entry to the history of the session.
     *
     * @param session the session
     * @param goalId goal the entry belongs to; may be {@code null}
     * @param fromUser whether the entry is a user input
     * @param text content of the entry; blank text is not recorded
     */
    void remember(Session session, String goalId, boolean fromUser, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        synchronized (session) {
            session.remember(new SessionEntry(clock.instant(), goalId, fromUser, text));
        }
    }

    /** Forgets a run that has no goal. */
    void forgetRunWithoutGoal(GoalRecord record) {
        runsWithoutGoal.remove(record.id(), record);
    }
}
