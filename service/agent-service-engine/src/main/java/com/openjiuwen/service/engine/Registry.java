/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.GoalExecutionQuery;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.SessionEntry;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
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

    /** How many subjects of one session keep a history. */
    static final int SUBJECT_LIMIT = 64;

    /** How many records of closed goals and ended runs are kept, for their history and their events. */
    static final int CLOSED_RECORD_LIMIT = 2000;

    /** What the engine keeps for one session. */
    static final class Session {
        // Pending goals and running count are guarded by the engine scheduling lock.
        private final ArrayDeque<GoalRecord> pending = new ArrayDeque<>();
        /** The last clarification put to a subject of the session: the goals offered and the input
         * that could not be placed. */
        private final Map<TrustedSubject, Clarified> clarifications = new HashMap<>();

        /** The recent inputs and answers, kept apart for each tenant, user and space of the session. */
        private final Map<TrustedSubject, Deque<SessionEntry>> histories = new HashMap<>();
        private int running;

        int running() {
            return running;
        }

        /** The goals that wait for their turn. Guarded by the engine scheduling lock. */
        ArrayDeque<GoalRecord> pending() {
            return pending;
        }

        /** The recent history of one subject of the session, oldest first. Only to be used while holding the monitor. */
        Deque<SessionEntry> history(TrustedSubject subject) {
            return histories.computeIfAbsent(subject, key -> new ArrayDeque<>());
        }

        void enter() {
            running++;
        }

        void leave() {
            running--;
        }

        void remember(TrustedSubject subject, SessionEntry entry) {
            Deque<SessionEntry> history = history(subject);
            history.addLast(entry);
            while (history.size() > HISTORY_LIMIT) {
                history.removeFirst();
            }
            while (histories.size() > SUBJECT_LIMIT) {
                histories.remove(histories.keySet().iterator().next());
            }
        }
    }

    private final ConcurrentMap<String, GoalRecord> goals = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GoalRecord> runsWithoutGoal = new ConcurrentHashMap<>();
    private record SessionId(String agentId, String sessionId) {
    }

    private final ConcurrentMap<SessionId, Session> sessions = new ConcurrentHashMap<>();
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

    /** Called after the engine workers have stopped, including for goals waiting for input. */
    void releaseHandlers(Consumer<GoalRecord> release) {
        goals.values().forEach(release);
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
        return sessions.computeIfAbsent(new SessionId(agentId, sessionId), key -> new Session());
    }

    /**
     * Returns the open goals of a session that run on behalf of a user, oldest first.
     *
     * @param agentId agent identifier
     * @param sessionId session identifier
     * @param subject identity on whose behalf the goals run
     * @return the open goals
     */
    List<GoalRecord> openGoals(String agentId, String sessionId, TrustedSubject subject) {
        List<GoalRecord> open = new ArrayList<>();
        for (GoalRecord record : goals.values()) {
            boolean sameAgent = agentId.equals(record.agentId());
            boolean sameSession = sessionId.equals(record.sessionId());
            if (sameAgent && sameSession && record.subject().equals(subject) && record.isOpen()) {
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
     * Returns the recent history of one subject of a session, oldest first. Subjects that share a
     * session identifier do not see each other's inputs and answers.
     *
     * @param session the session
     * @param subject the tenant, user and space the history belongs to
     * @return the history
     */
    static List<SessionEntry> history(Session session, TrustedSubject subject) {
        synchronized (session) {
            return List.copyOf(session.history(subject));
        }
    }

    /**
     * Adds an entry to the history of the session.
     *
     * @param session the session
     * @param subject the tenant, user and space the entry belongs to
     * @param goalId goal the entry belongs to; may be {@code null}
     * @param fromUser whether the entry is a user input
     * @param text content of the entry; blank text is not recorded
     */
    void remember(Session session, TrustedSubject subject, String goalId, boolean fromUser, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        synchronized (session) {
            session.remember(subject, new SessionEntry(clock.instant(), goalId, fromUser, text));
        }
    }

    /**
     * Remembers the goals a clarification offered to a subject, in the order they were numbered.
     *
     * @param session the session
     * @param subject the tenant, user and space the question was put to
     * @param goals the goals offered, first number first
     * @param text original input
     * @param control action to apply after selection, or null for a business input
     */
    static void clarify(Session session, TrustedSubject subject, List<GoalRecord> goals, String text, ControlAction control) {
        synchronized (session) {
            session.clarifications.put(subject, new Clarified(List.copyOf(goals), text, control));
        }
    }

    /**
     * Reads a reply to the last clarification of a subject: a number names the goal the input
     * belongs to. The question counts as answered whatever the reply says.
     *
     * @param session the session
     * @param subject the tenant, user and space that was asked
     * @param text the reply of the user
     * @return the goal the user chose together with the input that is to belong to it,
     *     {@code null} when no goal was chosen, and {@link #NO_CLARIFICATION} when the user was not
     *     asked or the reply is not a number
     */
    static Choice choice(Session session, TrustedSubject subject, String text) {
        Clarified clarified;
        synchronized (session) {
            clarified = session.clarifications.remove(subject);
        }
        if (clarified == null || text == null || !text.strip().matches("[1-9][0-9]?")) {
            return clarified == null ? NO_CLARIFICATION : null;
        }
        int index = Integer.parseInt(text.strip()) - 1;
        return index < clarified.goals().size() && clarified.goals().get(index).isOpen()
                ? new Choice(clarified.goals().get(index), clarified.text(), clarified.control()) : null;
    }

    /** Says that a reply is not an answer to a clarification of the runtime engine. */
    static final Choice NO_CLARIFICATION = new Choice(null, null, null);

    /** A clarification put to a subject: what was offered, and the input that was not placed. */
    private record Clarified(List<GoalRecord> goals, String text, ControlAction control) {
    }

    /** The goal a user chose with a number, and the input that belongs to it. */
    record Choice(GoalRecord goal, String text, ControlAction control) {
    }

    void retainClosed() {
        trim(goals);
        trim(runsWithoutGoal);
    }

    private static void trim(ConcurrentMap<String, GoalRecord> records) {
        List<GoalRecord> closed = new ArrayList<>();
        for (GoalRecord record : records.values()) {
            if (!record.isOpen()) {
                closed.add(record);
            }
        }
        if (closed.size() <= CLOSED_RECORD_LIMIT) {
            return;
        }
        closed.sort((first, second) -> first.firstRunAt().compareTo(second.firstRunAt()));
        for (GoalRecord record : closed.subList(0, closed.size() - CLOSED_RECORD_LIMIT)) {
            records.remove(record.id(), record);
        }
    }
}
