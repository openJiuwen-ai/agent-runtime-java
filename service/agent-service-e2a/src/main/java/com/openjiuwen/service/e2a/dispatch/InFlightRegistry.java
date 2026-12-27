/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bookkeeping of the requests and approvals that are in flight.
 *
 * <p>Three tables are kept:
 * <ul>
 *   <li>in-flight requests keyed by session id. Registration uses a put-if-absent, so of two requests for the
 *       same session that arrive together only one is accepted (invariant I5)</li>
 *   <li>pending approvals keyed by session id. A paused execution keeps its place here until it is answered,
 *       cancelled or abandoned</li>
 *   <li>sessions held by each connection, used to cancel everything a connection owned when it closes</li>
 * </ul>
 *
 * @since 2026-12-18
 */
final class InFlightRegistry {

    /** One accepted chat request that has not ended. */
    record Active(String sessionId, String requestId, String connectionId, AtomicBoolean cancelled,
        boolean isResume, AtomicInteger sequence, OrderedStreamSender outbound) {
    }

    /** An approval the execution is waiting for. */
    record PendingApproval(String requestId, List<String> toolCallIds, String event, Object interruptData) {
    }

    private final Map<String, Active> active = new ConcurrentHashMap<>();
    private final Map<String, PendingApproval> pending = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> connectionSessions = new ConcurrentHashMap<>();

    /**
     * Register a request. Fails when the session already has one in flight.
     *
     * @param entry the request
     * @return true when registered, false when the session is busy
     */
    boolean register(Active entry) {
        if (active.putIfAbsent(entry.sessionId(), entry) != null) {
            return false;
        }
        connectionSessions.computeIfAbsent(entry.connectionId(), ignored -> ConcurrentHashMap.newKeySet())
                .add(entry.sessionId());
        return true;
    }

    /**
     * Returns the in-flight request of a session, or {@code null}.
     *
     * @param sessionId the session whose in-flight request is looked up
     * @return the in-flight request of the session, or {@code null}
     */
    Active active(String sessionId) {
        return active.get(sessionId);
    }

    /**
     * Remove a request. Only the registered request itself can be removed.
     *
     * @param entry the request to release
     */
    void release(Active entry) {
        active.remove(entry.sessionId(), entry);
        Set<String> sessions = connectionSessions.get(entry.connectionId());
        if (sessions != null) {
            sessions.remove(entry.sessionId());
            if (sessions.isEmpty()) {
                connectionSessions.remove(entry.connectionId(), sessions);
            }
        }
    }

    /**
     * Record an approval a session is waiting for.
     *
     * @param sessionId session id
     * @param approval the approval
     */
    void park(String sessionId, PendingApproval approval) {
        pending.put(sessionId, approval);
    }

    /**
     * Returns the pending approval of a session, or {@code null}.
     *
     * @param sessionId the session whose pending approval is looked up
     * @return the pending approval of the session, or {@code null}
     */
    PendingApproval pending(String sessionId) {
        return pending.get(sessionId);
    }

    /**
     * Remove and return the pending approval of a session.
     *
     * @param sessionId session id
     * @return the approval, or null when none was pending
     */
    PendingApproval takePending(String sessionId) {
        return pending.remove(sessionId);
    }

    /**
     * Sessions a connection holds.
     *
     * @param connectionId connection id
     * @return an unmodifiable copy, empty when the connection holds none
     */
    Set<String> sessionsOf(String connectionId) {
        Set<String> sessions = connectionSessions.get(connectionId);
        return sessions == null ? Set.of() : Set.copyOf(sessions);
    }

    /**
     * Returns a snapshot of every in-flight request.
     *
     * @return a snapshot of every in-flight request
     */
    List<Active> all() {
        return List.copyOf(active.values());
    }

    /**
     * Returns a snapshot of every session with a pending approval.
     *
     * @return a snapshot of every session with a pending approval
     */
    Set<String> pendingSessions() {
        return new HashSet<>(pending.keySet());
    }

    /**
     * Remove every entry. Used on shutdown.
     */
    void clear() {
        active.clear();
        pending.clear();
        connectionSessions.clear();
    }
}
