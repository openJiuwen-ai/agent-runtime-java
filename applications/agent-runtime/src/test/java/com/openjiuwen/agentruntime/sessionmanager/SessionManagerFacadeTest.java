/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.map;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tests for the port of agent_runtime/session_manager/facade.py (scenario G notify_pod_dead idempotency and
 * scenario L reconcile_pods), following the behaviour the Python integration suite relies on.
 *
 * @since 2026-12-18
 */
class SessionManagerFacadeTest {
    @Test
    void reconcilePods_nonMemberOrIncompleteEntries_onlyNonMembersAreStale() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: one pod in use by a session (member of scope:pods)
            rt.seedTemplate(map());
            String podId = String.valueOf(rt.route("s1").get("pod_id"));
            List<Map<String, String>> view = List.of(
                Map.of("pod_id", podId, "scope_id", SCOPE),
                Map.of("pod_id", "ghost", "scope_id", SCOPE),
                Map.of("pod_id", "", "scope_id", SCOPE),
                Map.of("scope_id", SCOPE));
            // When
            Map<String, List<Map<String, String>>> result = rt.smFacade.reconcilePods(view);
            // Then
            assertThat(result).containsOnlyKeys("stale");
            assertThat(result.get("stale")).containsExactly(Map.of("pod_id", "ghost", "scope_id", SCOPE));
        }
    }

    @Test
    void notifyPodDead_calledTwice_secondCallHasNoEffect() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(map());
            String podId = String.valueOf(rt.route("s1").get("pod_id"));
            // When
            Map<String, List<String>> first = rt.smFacade.notifyPodDead(podId);
            Map<String, List<String>> second = rt.smFacade.notifyPodDead(podId);
            // Then
            assertThat(first.get("invalidated")).containsExactly("s1");
            assertThat(second.get("invalidated")).isEmpty();
            assertThat(rt.smState.scopePodIds(SCOPE)).doesNotContain(podId);
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isZero();
        }
    }
}
