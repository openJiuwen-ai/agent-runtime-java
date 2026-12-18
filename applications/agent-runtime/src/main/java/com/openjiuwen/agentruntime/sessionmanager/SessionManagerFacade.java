/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of agent_runtime/session_manager/facade.py.
 *
 * <p>SessionManagerFacade: the in-process entry point for RM to SM calls (SM design sections 2.3 / 2.5).
 * <ul>
 *   <li>{@link #notifyPodDead(String)}: both pod death and reclaim are cleaned through here (scenario G):
 *       evict session by session (releasing quota), then remove every SM registration of that pod;
 *       idempotent.</li>
 *   <li>{@link #reconcilePods(List)}: orphan reconciliation (scenario L): for each (pod, scope) SM checks
 *       membership of {@code scope:pods}; a non-member means SM no longer uses it, so it is stale.
 *       Read-only, idempotent and one-directional.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public class SessionManagerFacade {
    private static final Logger LOG = LoggerFactory.getLogger(SessionManagerFacade.class);

    private final SessionState state;

    /**
     * Creates the facade over the shared SM state.
     *
     * @param smState session manager Redis state
     */
    public SessionManagerFacade(SessionState smState) {
        this.state = Objects.requireNonNull(smState, "smState");
    }

    /**
     * Returns the underlying SM state (Python attribute {@code state}).
     *
     * @return the session state
     */
    public SessionState state() {
        return state;
    }

    /**
     * Cleans every session and registration on a dead pod.
     *
     * <p>Idempotent: on a repeated call the reverse lookup of scopes is empty, so there is no side effect.
     *
     * @param podId the dead pod
     * @return {@code {"invalidated": [session_id, ...]}}
     */
    public Map<String, List<String>> notifyPodDead(String podId) {
        List<String> invalidated = new ArrayList<>();
        for (String scopeId : state.podScopes(podId)) {
            for (String sessionId : state.podSessionIds(scopeId, podId)) {
                // Atomic: removes the session from all four places at once.
                state.evict(sessionId);
                invalidated.add(sessionId);
            }
            state.cleanupPod(scopeId, podId);
        }
        if (!invalidated.isEmpty()) {
            LOG.warn("notify_pod_dead: pod={} invalidated_sessions={}", podId, invalidated);
        } else {
            LOG.info("notify_pod_dead: pod={} no affected sessions", podId);
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        result.put("invalidated", invalidated);
        return result;
    }

    /**
     * Orphan reconciliation: among the (pod, scope) pairs RM holds, mark those SM no longer routes to as stale.
     *
     * <p>Stale means not a member of {@code scope:{scope_id}:pods} (SM already removed it through idle_consider
     * or notify_pod_dead ZREM), so a pod that still has active sessions is never killed by mistake.
     *
     * @param view RM view, entries with {@code pod_id} and {@code scope_id}
     * @return {@code {"stale": [{"pod_id": ..., "scope_id": ...}, ...]}}
     */
    public Map<String, List<Map<String, String>>> reconcilePods(List<Map<String, String>> view) {
        List<Map<String, String>> stale = new ArrayList<>();
        for (Map<String, String> entry : view) {
            String podId = valueOrEmpty(entry.get("pod_id"));
            String scopeId = valueOrEmpty(entry.get("scope_id"));
            if (podId.isEmpty() || scopeId.isEmpty()) {
                continue;
            }
            Double score = state.redis().opsForZSet().score(state.k().scopePods(scopeId), podId);
            if (score == null) {
                Map<String, String> item = new LinkedHashMap<>();
                item.put("pod_id", podId);
                item.put("scope_id", scopeId);
                stale.add(item);
            }
        }
        if (!stale.isEmpty()) {
            LOG.info("reconcile_pods: stale={}", stale);
        }
        Map<String, List<Map<String, String>>> result = new LinkedHashMap<>();
        result.put("stale", stale);
        return result;
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }
}
