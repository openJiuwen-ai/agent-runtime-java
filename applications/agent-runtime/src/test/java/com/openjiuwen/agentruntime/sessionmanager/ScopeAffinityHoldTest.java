/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.map;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.scope;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Port of tests/integration/test_scope_affinity_hold.py.
 *
 * <p>Scope affinity hold (2026-09-scope-affinity-hold, issue #152): affinity only requires "binding + pod
 * alive" (recomputed rules only serve new placements); routing-excluding changes (expression change, enabled
 * to disabled, scope deletion) bump the generation through config_sync and go through the sunset drain window:
 * existing sessions keep the old pool inside the window, after the pod is reclaimed they rebind under the new
 * rules; new sessions follow the new rules at once. Index re-ordering triggers no sunset (path A, zero
 * disturbance). Real business paths with a small TTL that expires naturally.
 *
 * @since 2026-12-18
 */
class ScopeAffinityHoldTest {
    private static final String FB = "scope-fb";

    private static Map<String, Object> template(int sessionTtl, int podTtl) {
        return map("template_id", "tpl-1", "agent_image", "agentserver:1.0", "namespace", "default",
            "scope_concurrency", 3, "pod_concurrency", 2, "session_ttl", sessionTtl, "pod_ttl", podTtl,
            "min_idle_pods", 0);
    }

    /** Seeds scope-main (matched by group) plus scope-fb (catch-all fallback) with a small natural TTL. */
    private static void sync(SmRuntimeFixture rt, boolean main, boolean mainEnabled, String mainExpr,
        int mainIndex, int sessionTtl) {
        List<Map<String, Object>> scopes = new ArrayList<>();
        if (main) {
            Map<String, Object> body = scope(SCOPE, mainIndex, "tpl-1", mainExpr);
            if (!mainEnabled) {
                body.put("enabled", false);
            }
            scopes.add(body);
        }
        scopes.add(scope(FB, 100, "tpl-1", ""));
        rt.configStore.configSync(SmRuntimeFixture.splitSyncPayload(List.of(template(sessionTtl, 1)), scopes));
    }

    private static void sync(SmRuntimeFixture rt) {
        sync(rt, true, true, "group_id in ('grp')", 0, 1);
    }

    private static String bindingScope(SmRuntimeFixture rt, String sessionId) {
        Object value = rt.redis.opsForHash().get(rt.smState.k().session(sessionId), "scope_id");
        return value == null ? null : value.toString();
    }

    @Test
    void route_priorityReorder_zeroDisturbance() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: team(20) and main(10) both match ga; the old session lands in main
            sync(rt, true, true, "group_id in ('ga')", 10, 60);
            rt.configStore.configSync(SmRuntimeFixture.splitSyncPayload(List.of(template(60, 60)), List.of(
                scope(SCOPE, 10, "tpl-1", "group_id in ('ga')"),
                scope("team", 20, "tpl-1", "group_id in ('ga')"))));
            String pod = (String) rt.route("sess_1", "ga", null).get("pod_id");
            rt.genBumps.clear();
            // When: team.index 20 -> 5 (preference order only)
            rt.configStore.configSync(SmRuntimeFixture.splitSyncPayload(List.of(template(60, 60)), List.of(
                scope(SCOPE, 10, "tpl-1", "group_id in ('ga')"),
                scope("team", 5, "tpl-1", "group_id in ('ga')"))));
            // Then: no bump, no drain; old session undisturbed, new session goes to team
            assertThat(rt.genBumps).isEmpty();
            assertThat(rt.rmState.drainUntil(SCOPE)).isEmpty();
            assertThat(rt.rmState.drainUntil("team")).isEmpty();
            assertThat(rt.route("sess_1", "ga", null).get("pod_id")).isEqualTo(pod);
            assertThat(bindingScope(rt, "sess_1")).isEqualTo(SCOPE);
            rt.route("sess_2", "ga", null);
            assertThat(bindingScope(rt, "sess_2")).isEqualTo("team");
        }
    }

    @Test
    void route_disabledScope_drainsThenRebinds() throws InterruptedException {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: sess_1 bound to main
            sync(rt);
            String pod = (String) rt.route("sess_1").get("pod_id");
            assertThat(bindingScope(rt, "sess_1")).isEqualTo(SCOPE);
            rt.genBumps.clear();
            // When: residual enabled=false is treated as deletion (fallback stays)
            sync(rt, true, false, "group_id in ('grp')", 0, 1);
            // Then: bump + drain epoch; old session keeps its pod, new session goes to the fallback
            assertThat(rt.genBumps).containsExactly(SCOPE);
            assertThat(rt.rmState.drainUntil(SCOPE)).isPresent();
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo(pod);
            rt.route("sess_2");
            assertThat(bindingScope(rt, "sess_2")).isEqualTo(FB);

            // Natural expiry: session_ttl=1 -> expired -> empty-pod pass -> idle -> reclaim past the window
            Thread.sleep(1200);
            rt.smSweeper.sweepOnce();
            SmRuntimeFixture.await(() -> !rt.rmState.idlePods(SCOPE).isEmpty(), 2000);
            rt.rmSweeper.reconcileOnce();
            rt.rmSweeper.reclaimOnce();
            assertThat(rt.rmState.allPodIds()).doesNotContain(pod);
            assertThat(rt.rmState.drainUntil(SCOPE)).isEmpty();
            // The old session again: bound pod is gone -> rebind -> new rules put it in the fallback
            Map<String, Object> again = rt.route("sess_1");
            assertThat(again.get("pod_id")).isNotEqualTo(pod);
            assertThat(bindingScope(rt, "sess_1")).isEqualTo(FB);
        }
    }

    @Test
    void route_rulesChange_sunsetsCandidatesKeepsAffinity() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            sync(rt);
            Map<String, Object> first = rt.route("sess_1");
            rt.genBumps.clear();
            // When: grp loses the match
            sync(rt, true, true, "group_id in ('other')", 0, 1);
            // Then: bump + soft removal of candidates; old session same pod, new session to the fallback
            assertThat(rt.genBumps).containsExactly(SCOPE);
            assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
            assertThat(rt.rmState.drainUntil(SCOPE)).isPresent();
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo(first.get("pod_id"));
            rt.route("sess_2");
            assertThat(bindingScope(rt, "sess_2")).isEqualTo(FB);
        }
    }

    @Test
    void route_deletedScope_bumpsAndDrains() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            sync(rt);
            Map<String, Object> first = rt.route("sess_1");
            rt.genBumps.clear();
            rt.poolPushes.clear();
            // When: main removed from the payload
            sync(rt, false, true, "group_id in ('grp')", 0, 1);
            // Then: bump, min_idle=0 push without pod_spec but with session_ttl, drain epoch, affinity kept
            assertThat(rt.genBumps).containsExactly(SCOPE);
            assertThat(rt.rmState.drainUntil(SCOPE)).isPresent();
            List<Object[]> drop = rt.poolPushes.stream().filter(p -> SCOPE.equals(p[0])).toList();
            assertThat(drop).isNotEmpty();
            Object[] last = drop.get(drop.size() - 1);
            assertThat(last[2]).isNull();
            assertThat(((Map<?, ?>) last[1]).containsKey("session_ttl")).isTrue();
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo(first.get("pod_id"));
        }
    }

    @Test
    void route_afterPodDeath_rebindsIntoResolvedScope() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: the bound pod disappears (notify_pod_dead)
            rt.seedTemplate(Map.of());
            Map<String, Object> first = rt.route("sess_1");
            rt.smFacade.notifyPodDead((String) first.get("pod_id"));
            // When: a separate request id (RM idempotency would replay the first acquire)
            Map<String, Object> second = rt.route("sess_1", "grp", "req-h5-retry");
            // Then: placed again in the same scope on a new pod, old quota released
            assertThat(second.get("pod_id")).isNotEqualTo(first.get("pod_id"));
            assertThat(bindingScope(rt, "sess_1")).isEqualTo(SCOPE);
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isEqualTo(1L);
        }
    }
}
