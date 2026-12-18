/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.NoPodAvailable;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Port of the SM orchestration branches of tests/integration/test_corner_cases.py
 * ({@code test_route_and_touch_reject_missing_params}, {@code test_route_after_pod_death_cleanup_deploys_new},
 * {@code test_session_moving_scope_keeps_active_binding},
 * {@code test_route_maps_rm_drift_max_pods_to_no_pod_available}, {@code test_touch_falls_back_to_default_ttl},
 * {@code test_need_acquire_respects_total_route_budget}).
 *
 * @since 2026-12-18
 */
class SessionOrchestratorTest {
    @Test
    void routeAndTouch_missingOrUnsafeParams_raiseInvalidParams() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(map());
            SessionOrchestrator o = rt.orchestrator;
            // When / Then: any of session/group/bot/user empty -> InvalidParams (400)
            assertThatThrownBy(() -> o.route("r1", "", "grp", "bot", "u")).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> o.route("r2", "s", "", "bot", "u")).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> o.route("r3", "s", "grp", "", "u")).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> o.route("r4", "s", "grp", "bot", "")).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> o.route("r4b", "s", "grp", "bot", null))
                .isInstanceOf(InvalidParams.class)
                .hasMessage("route requires session_id/group_id/bot_id/user_id, got session_id='s' "
                    + "group_id='grp' bot_id='bot' user_id=None");
            assertThatThrownBy(() -> o.touch("")).isInstanceOf(InvalidParams.class)
                .hasMessage("touch requires session_id");
            // session_id goes into key names: '{' / '}' break Redis Cluster hash tag slot affinity
            assertThatThrownBy(() -> o.route("r5", "s{bad", "grp", "bot", "u"))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("must not contain");
            assertThatThrownBy(() -> o.touch("s}bad"))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("must not contain");
        }
    }

    @Test
    void route_afterPodDeathCleanup_deploysNewPod() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(map());
            Map<String, Object> first = rt.route("sess_1");
            rt.smFacade.notifyPodDead(String.valueOf(first.get("pod_id")));
            // When
            Map<String, Object> second = rt.route("sess_2");
            // Then
            assertThat(second.get("pod_id")).isNotEqualTo(first.get("pod_id"));
            assertThat(rt.smState.scopePodIds(SCOPE)).containsExactly(String.valueOf(second.get("pod_id")));
        }
    }

    @Test
    void route_resolvedScopeChangesForActiveSession_keepsBinding() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: a group-specific scope (index 0) ahead of the catch-all
            rt.seedTemplate(map());
            Map<String, Object> tpl = map("template_id", "tpl-1", "agent_image", "agentserver:1.0",
                "namespace", "default");
            rt.configStore.configSync(SmRuntimeFixture.splitSyncPayload(List.of(tpl), List.of(
                SmRuntimeFixture.scope("scope-ga", 0, "tpl-1", "group_id in ('ga')"),
                SmRuntimeFixture.scope(SCOPE, 100, "tpl-1", ""))));
            // When
            Map<String, Object> first = rt.route("sess_1", "grp", "req-move-1");
            Map<String, Object> second = rt.route("sess_1", "ga", "req-move-2");
            // Then: affinity hold, no migration
            assertThat(second.get("pod_id")).isEqualTo(first.get("pod_id"));
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isEqualTo(1L);
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions("scope-ga"))).isZero();
            assertThat(rt.redis.opsForHash().get(rt.smState.k().session("sess_1"), "scope_id")).isEqualTo(SCOPE);
        }
    }

    private static void clearCandidates(SmRuntimeFixture rt) {
        // Simulates a transient SM candidate drift (concurrent cleanup): only the zset, RM pool untouched
        for (String pod : rt.smState.scopePodIds(SCOPE)) {
            rt.redis.opsForZSet().remove(rt.smState.k().scopePods(SCOPE), pod);
        }
    }

    @Test
    void route_rmPoolFullAfterCandidateDrift_mapsToNoPodAvailable() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: max_pods = 2, pod_1 at 2/2
            rt.seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
            rt.route("s1");
            rt.route("s2");
            clearCandidates(rt);
            rt.route("s3");
            clearCandidates(rt);
            // When / Then: RM pool full (2/2) -> 503 instead of waiting forever
            assertThatThrownBy(() -> rt.route("s4"))
                .isInstanceOf(NoPodAvailable.class)
                .hasMessage("scope scope-main reached max_pods=2");
        }
    }

    @Test
    void touch_sessionHashWithoutSessionTtl_fallsBackToDefaultTtl() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(map());
            rt.route("sess_1");
            rt.redis.opsForHash().delete(rt.smState.k().session("sess_1"), "session_ttl");
            long before = Instant.now().getEpochSecond();
            // When
            boolean touched = rt.orchestrator.touch("sess_1");
            // Then: default_session_ttl = 60
            assertThat(touched).isTrue();
            Double expiry = rt.redis.opsForZSet().score(rt.smState.k().sessionExpiry(), "sess_1");
            assertThat(expiry).isBetween((double) before + 60, (double) Instant.now().getEpochSecond() + 61);
        }
    }

    @Test
    void route_acquireSlowerThanTotalBudget_failsWithBudgetExhausted() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: budget = ready_timeout (1 s) + margin patched to 0; acquire takes 1.3 s
            rt.seedTemplate(map("scope_concurrency", 1, "pod_concurrency", 1, "max_pods", 2, "ready_timeout", 1));
            ResourceManagerFacade slow = spy(rt.rmFacade);
            doAnswer(inv -> {
                Thread.sleep(1300);
                return inv.callRealMethod();
            }).when(slow).acquire(anyString(), any(), any(), any());
            SessionOrchestrator o = rt.newOrchestrator(rt.smState, slow);
            o.routeBudgetMarginSec = 0.0;
            // When / Then
            assertThatThrownBy(() -> o.route("req-sess-budget", "sess-budget", "grp", "bot", "user"))
                .isInstanceOf(NoPodAvailable.class)
                .hasMessageContaining("budget");
            // The result of the one acquire is kept (a retry with the same request_id replays it)
            assertThat(rt.rmState.podCount(SCOPE)).isEqualTo(1);
        }
    }
}
