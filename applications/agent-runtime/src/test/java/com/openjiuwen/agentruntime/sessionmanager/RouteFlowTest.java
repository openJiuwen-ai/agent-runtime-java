/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.openjiuwen.agentruntime.Errors;
import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.NoPodAvailable;
import com.openjiuwen.agentruntime.ScopeFull;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

/**
 * Port of tests/integration/test_route_flow.py.
 *
 * <p>Full component chain: route / touch / sweeper / notify (scenarios A/B/C/D/E/F/G). SM (orchestrator +
 * config_store + sweeper) and RM (orchestrator, FakeK8s) call each other for real over a shared in-process
 * Redis, configuration in SQLite. Sample configuration: scope_concurrency=3, pod_concurrency=2 (max_pods=2),
 * session_ttl=60.
 *
 * @since 2026-12-18
 */
class RouteFlowTest {
    private static long nowTs() {
        return Instant.now().getEpochSecond();
    }

    // ---------------------------------------------------------------- scenarios B/C: route chain

    @Test
    void route_firstSession_deploysPod() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: a seeded template and no pod
            rt.seedTemplate(Map.of());
            // When
            Map<String, Object> result = rt.route("sess_1");
            // Then: RM deploys, SM registers the candidate and takes a slot
            assertThat((String) result.get("pod_id")).startsWith("agentserver-");
            assertThat((String) result.get("pod_sse_url")).startsWith("http://10.42.");
            assertThat(rt.smState.scopePodIds(SCOPE)).containsExactly((String) result.get("pod_id"));
            assertThat(rt.redis.opsForSet().size(rt.smState.k().podsRegistered())).isEqualTo(1L);
            assertThat(rt.rmState.podCount(SCOPE)).isEqualTo(1);
        }
    }

    @Test
    void route_sameSession_sticksToPod() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            // When: scenario A, the same session routes twice
            Map<String, Object> first = rt.route("sess_1");
            Map<String, Object> second = rt.route("sess_1");
            // Then: same pod, no extra slot
            assertThat(second.get("pod_id")).isEqualTo(first.get("pod_id"));
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isEqualTo(1L);
        }
    }

    @Test
    void route_thirdSession_packsFirstFitThenScalesOut() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            // When
            Map<String, Object> r1 = rt.route("sess_1");
            Map<String, Object> r2 = rt.route("sess_2");
            Map<String, Object> r3 = rt.route("sess_3");
            // Then: first-fit packing, full pod scales out +1
            assertThat(r2.get("pod_id")).isEqualTo(r1.get("pod_id"));
            assertThat(r3.get("pod_id")).isNotEqualTo(r1.get("pod_id"));
            assertThat(rt.smState.scopePodIds(SCOPE)).hasSize(2);
        }
    }

    @Test
    void route_allPodsFullAtMaxPods_failsFastWithScopeFull() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: max_pods=2, four sessions fill both pods
            rt.seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
            rt.route("sess_1");
            rt.route("sess_2");
            rt.route("sess_3");
            rt.route("sess_4");
            // When: the fifth session routes
            long t0 = System.nanoTime();
            // Then: immediate 503 SCOPE_FULL with retry_after, no waiters key
            assertThatThrownBy(() -> rt.route("sess_5"))
                .isInstanceOfSatisfying(ScopeFull.class, exc -> {
                    assertThat(exc.retryAfter()).isEqualTo(1);
                    assertThat(exc.code()).isEqualTo("SCOPE_FULL");
                });
            assertThat((System.nanoTime() - t0) / 1e9).isLessThan(1.0);
            assertThat(Errors.HTTP_STATUS_MAP.get("SCOPE_FULL")).isEqualTo(503);
            assertThat(rt.redis.keys(rt.smState.prefix() + ":scope:" + SCOPE + ":waiters")).isEmpty();
        }
    }

    // ---------------------------------------------------------------- scenario E: touch

    @Test
    void touch_existingAndMissing_refreshesOrReportsMiss() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            rt.route("sess_1");
            // When / Then
            assertThat(rt.orchestrator.touch("sess_1")).isTrue();
            assertThat(rt.orchestrator.touch("nope")).isFalse();
        }
    }

    // ---------------------------------------------------------------- scenario D: ageing reclaim chain

    @Test
    void sweepOnce_expiredSession_evictsAndNotifiesIdle() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: a session whose expiry moved into the past (no real sleep)
            rt.seedTemplate(Map.of());
            String podId = (String) rt.route("sess_1").get("pod_id");
            rt.redis.opsForZSet().add(rt.smState.k().sessionExpiry(), "sess_1", nowTs() - 1);
            rt.redis.opsForHash().put(rt.smState.k().session("sess_1"), "expiry", String.valueOf(nowTs() - 1));
            List<String[]> notified = new CopyOnWriteArrayList<>();
            ResourceManagerFacade spyRm = spy(rt.rmFacade);
            doAnswer(inv -> {
                notified.add(new String[] {inv.getArgument(0), inv.getArgument(1)});
                return inv.callRealMethod();
            }).when(spyRm).idleConsider(anyString(), anyString());
            try (SessionSweeper sweeper = new SessionSweeper(rt.smState, spyRm)) {
                // When
                sweeper.sweepOnce();
                // Then: idle_consider is fire-and-forget; SM ZREM, RM idle pool, registration kept
                assertThat(SmRuntimeFixture.await(() -> rt.rmState.idlePods(SCOPE).contains(podId), 2000)).isTrue();
            }
            assertThat(notified).hasSize(1);
            assertThat(notified.get(0)).containsExactly(podId, SCOPE);
            assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
            assertThat(rt.redis.opsForSet().isMember(rt.smState.k().podsRegistered(), SCOPE + ":" + podId))
                .isTrue();
        }
    }

    @Test
    void reclaimOnce_idlePastPodTtl_deletesPurgesAndNotifies() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: scenario K, pod_ttl=100 and an expired session swept to idle
            rt.seedTemplate(map("pod_ttl", 100));
            String podId = (String) rt.route("sess_1").get("pod_id");
            rt.redis.opsForHash().put(rt.smState.k().session("sess_1"), "expiry", String.valueOf(nowTs() - 1));
            rt.redis.opsForZSet().add(rt.smState.k().sessionExpiry(), "sess_1", nowTs() - 1);
            rt.smSweeper.sweepOnce();
            assertThat(SmRuntimeFixture.await(() -> rt.rmState.idlePods(SCOPE).contains(podId), 2000)).isTrue();
            // When: idle_since moved 101 s back, reclaim runs
            rt.redis.opsForValue().set(rt.rmState.k().podIdleSince(podId), String.valueOf(nowTs() - 101));
            rt.rmSweeper.reclaimOnce();
            // Then: K8s delete + RM PURGE + SM notify cleanup
            assertThat(rt.k8s.deleted).contains(podId);
            assertThat(rt.rmState.allPodIds()).doesNotContain(podId);
            assertThat(rt.smState.registeredPods()).isEmpty();
            assertThat(rt.redis.hasKey(rt.smState.k().podInfo(SCOPE, podId))).isFalse();
        }
    }

    // ---------------------------------------------------------------- scenario G: notify_pod_dead

    @Test
    void notifyPodDead_boundSession_cleansSessionsAndRegistrations() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            String podId = (String) rt.route("sess_1").get("pod_id");
            // When
            Map<String, List<String>> invalidated = rt.smFacade.notifyPodDead(podId);
            // Then: session gone from all four places, registrations gone, idempotent
            assertThat(invalidated).isEqualTo(Map.of("invalidated", List.of("sess_1")));
            assertThat(rt.redis.hasKey(rt.smState.k().session("sess_1"))).isFalse();
            assertThat(rt.smState.registeredPods()).isEmpty();
            assertThat(rt.smState.podScopes(podId)).isEmpty();
            assertThat(rt.smFacade.notifyPodDead(podId)).isEqualTo(Map.of("invalidated", List.of()));
        }
    }

    // ---------------------------------------------------------------- scenario I: acquire reuses a warm pod

    @Test
    void route_afterPodTurnedIdle_reusesWarmPod() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: the first pod emptied and moved to idle
            rt.seedTemplate(map("min_idle_pods", 1));
            Map<String, Object> first = rt.route("sess_1");
            String podId = (String) first.get("pod_id");
            rt.smState.evict("sess_1");
            assertThat(rt.smState.sweepIdleNotify(SCOPE, podId)).isTrue();
            rt.rmFacade.idleConsider(podId, SCOPE);
            // When
            Map<String, Object> result = rt.route("sess_2");
            // Then: warm pod reused, zero deploys
            assertThat(result.get("pod_id")).isEqualTo(podId);
            assertThat(rt.rmState.idlePods(SCOPE)).isEmpty();
        }
    }

    @Test
    void autoscaleOnce_podInUse_prewarmsToMinIdle() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: scenario H, min_idle_pods=1 and the only pod in use
            rt.seedTemplate(map("min_idle_pods", 1));
            rt.route("sess_1");
            assertThat(rt.rmState.idlePods(SCOPE)).isEmpty();
            // When
            rt.rmSweeper.autoscaleOnce();
            // Then: one warm spare that exists and is ready in K8s
            List<String> idle = rt.rmState.idlePods(SCOPE);
            assertThat(idle).hasSize(1);
            assertThat(rt.k8s.getPod(idle.get(0), "default")).hasValueSatisfying(pod -> assertThat(pod.ready())
                .isTrue());
        }
    }

    @Test
    void route_deployFailure_raisesNoPodAvailableAndRetrySucceeds() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            rt.k8s.setDeployFailures(1);
            // When / Then: DeployFailed mapped to NO_POD_AVAILABLE, placeholder cleared
            assertThatThrownBy(() -> rt.route("sess_1")).isInstanceOf(NoPodAvailable.class);
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
            // And a retry succeeds
            Map<String, Object> result = rt.route("sess_1", "grp", "req-retry");
            assertThat((String) result.get("pod_id")).isNotEmpty();
        }
    }

    // ---------------------------------------------------------------- rebind

    @Test
    void rebind_tempKeyToRealId_restoresSingleSlotAndAffinity() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: create routed with a temporary key
            rt.seedTemplate(Map.of());
            String temp = "webhttp_543f23f0f3ad";
            String real = "web_1a0bdc6eef0_3c4917fe393f";
            Map<String, Object> first = rt.route(temp);
            // When
            Map<String, Object> result = rt.orchestrator.rebind("req-rebind-1", temp, real);
            // Then: one slot for the real id, affinity to the original pod
            assertThat(result.get("action")).isEqualTo("rebound");
            assertThat(result.get("pod_id")).isEqualTo(first.get("pod_id"));
            assertThat(rt.redis.opsForSet().members(rt.smState.k().scopeSessions(SCOPE))).containsExactly(real);
            assertThat(rt.redis.opsForSet().members(
                rt.smState.k().podSessions(SCOPE, (String) first.get("pod_id")))).containsExactly(real);
            Map<String, Object> second = rt.route(real);
            assertThat(second.get("pod_id")).isEqualTo(first.get("pod_id"));
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isEqualTo(1L);
        }
    }

    @Test
    void rebind_replay_isNoop() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            rt.route("temp_1");
            // When
            Map<String, Object> first = rt.orchestrator.rebind("req-rb-1", "temp_1", "real_1");
            Map<String, Object> replay = rt.orchestrator.rebind("req-rb-2", "temp_1", "real_1");
            // Then
            assertThat(first.get("action")).isEqualTo("rebound");
            assertThat(replay.get("action")).isEqualTo("noop");
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isEqualTo(1L);
        }
    }

    @Test
    void rebind_emptyTarget_evictsAndFreesScopeSlot() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: the only slot taken
            rt.seedTemplate(map("scope_concurrency", 1, "pod_concurrency", 1));
            rt.route("temp_fail");
            // When
            Map<String, Object> result = rt.orchestrator.rebind("req-rb-3", "temp_fail", null);
            // Then: slot released immediately, a new session routes
            assertThat(result.get("action")).isEqualTo("evicted");
            assertThat((String) rt.route("sess_next").get("pod_id")).isNotEmpty();
        }
    }

    @Test
    void rebind_invalidIds_raiseInvalidParams() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            // When / Then
            assertThatThrownBy(() -> rt.orchestrator.rebind("req-rb-4", "", "real_x"))
                .isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> rt.orchestrator.rebind("req-rb-5", "temp{bad", "real_x"))
                .isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> rt.orchestrator.rebind("req-rb-6", "temp_ok", "real{bad"))
                .isInstanceOf(InvalidParams.class);
        }
    }
}
