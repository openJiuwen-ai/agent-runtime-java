/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static com.openjiuwen.agentruntime.IntegrationRuntime.SCOPE;
import static com.openjiuwen.agentruntime.IntegrationRuntime.map;
import static com.openjiuwen.agentruntime.IntegrationRuntime.scope;
import static com.openjiuwen.agentruntime.IntegrationRuntime.splitSyncPayload;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Port of tests/integration/test_force_refresh.py.
 *
 * <p>config_refresh (forced refresh, scenario M-R) natural aging net: same method as test_audit_repro (real
 * business paths only, short TTLs expiring naturally, no rewound pointers or hand-edited keys); asserts the full
 * sunset loop: soft removal, affinity hold, natural idle, reclaim by generation, autoscale rebuild from the stored
 * configuration (new pods carry the new generation).
 *
 * @since 2026-12-18
 */
class ForceRefreshTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static Map<String, Object> tpl(Object... overrides) {
        Map<String, Object> base = IntegrationRuntime.defaultTemplate("tpl-1");
        base.put("max_pods", 5);
        base.putAll(map(overrides));
        return base;
    }

    private static Map<String, Object> syncPayload(Map<String, Object> template) {
        return splitSyncPayload(List.of(template),
            List.of(scope(SCOPE, 0, (String) template.get("template_id"), "")));
    }

    @Test
    void r1_fullNaturalCycle_drainAndRebuild() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given
            rt.seedTemplate(map("min_idle_pods", 1, "session_ttl", 1, "pod_ttl", 2));
            String oldPod = (String) rt.route("sess_1").get("pod_id");
            // When refreshed
            Map<String, Object> result = rt.configStore.configRefresh();
            // Then
            assertThat(result).containsEntry("generations", Map.of(SCOPE, 1)).containsEntry("pods_sunset", 1);
            // affinity: the old pod keeps serving the existing session
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo(oldPod);
            assertThat(rt.orchestrator.touch("sess_1")).isTrue();
            // natural expiry -> idle -> really past pod_ttl -> reclaim removes the old generation
            assertThat(rt.naturalIdle(1600)).isEqualTo(oldPod);
            IntegrationRuntime.sleep(2200);
            rt.rmSweeper.reclaimOnce();
            assertThat(rt.rmState.allPodIds()).doesNotContain(oldPod);
            assertThat(rt.k8s.deleted).contains(oldPod);
            assertThat(rt.smState.registeredPods()).doesNotContain(SCOPE + ":" + oldPod);
            // autoscale rebuilds a warm pod with the current generation
            rt.rmSweeper.autoscaleOnce();
            Map<String, String> cfg = rt.rmState.loadScopeConfig(SCOPE);
            List<String> idle = rt.rmState.idlePods(SCOPE);
            assertThat(idle).hasSize(1);
            Map<String, String> info = rt.rmState.podInfo(idle.get(0));
            assertThat(info.get("generation")).isEqualTo(cfg.get("generation")).isEqualTo("1");
            assertThat(info.get("deploy_ver")).isEqualTo(cfg.get("deploy_ver"));
        }
    }

    @Test
    void r2_repeatRefresh_converges() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given (session_ttl=1: the drain window and pod_ttl=1 are both covered by a 1.2 s sleep)
            rt.seedTemplate(map("min_idle_pods", 1, "session_ttl", 1, "pod_ttl", 1));
            rt.rmSweeper.autoscaleOnce(); // P1 (gen "")
            String p1 = rt.rmState.allPodIds().get(0);
            // When refreshed twice with interleaved ticks
            Map<String, Object> r1 = rt.configStore.configRefresh(); // gen 1
            rt.rmSweeper.autoscaleOnce(); // P2 (gen 1)
            IntegrationRuntime.sleep(1200);
            rt.rmSweeper.reclaimOnce();
            assertThat(rt.rmState.allPodIds()).doesNotContain(p1);
            Map<String, Object> r2 = rt.configStore.configRefresh(); // gen 2
            rt.rmSweeper.autoscaleOnce(); // P3 (gen 2)
            String cfgGen = rt.rmState.loadScopeConfig(SCOPE).get("generation");
            IntegrationRuntime.sleep(1200);
            rt.rmSweeper.reclaimOnce();
            // Then only the newest generation's warm pod survives
            List<String> survivors = rt.rmState.allPodIds();
            assertThat(survivors).hasSize(1);
            assertThat(rt.rmState.podInfo(survivors.get(0)).get("generation")).isEqualTo(cfgGen);
            assertThat(r1).containsEntry("generations", Map.of(SCOPE, 1));
            assertThat(r2).containsEntry("generations", Map.of(SCOPE, 2));
        }
    }

    @Test
    void r3_refreshThenSync_guardAgainstCurrentVersion() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given an old-generation pod turned idle after a refresh
            rt.seedTemplate(map("agent_image", "agentserver:1.0", "session_ttl", 1, "pod_ttl", 2));
            rt.route("sess_1");
            rt.configStore.configRefresh();
            String oldPod = rt.naturalIdle(1600);
            // When a class B change (same deploy_ver; pod_ttl stays 2) and a class A change are pushed
            Map<String, Object> b = rt.configStore.configSync(syncPayload(
                tpl("agent_image", "agentserver:1.0", "session_ttl", 99, "pod_ttl", 2)));
            Map<String, Object> a = rt.configStore.configSync(syncPayload(
                tpl("agent_image", "agentserver:2.0", "pod_ttl", 2)));
            // Then both pass (the guard compares against the current version)
            assertThat(b).containsEntry("ok", true);
            assertThat(a).containsEntry("ok", true);
            // the old pod (ver and gen behind, drain window passed) is reclaimed without aging
            rt.rmSweeper.reclaimOnce();
            assertThat(rt.rmState.allPodIds()).doesNotContain(oldPod);
            assertThat(rt.rmState.loadScopeConfig(SCOPE).get("pod_spec_json")).contains("agentserver:2.0");
        }
    }

    @Test
    void r4_rebuild_usesCachedPodSpec() throws JsonProcessingException {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given
            rt.seedTemplate(map("min_idle_pods", 1, "agent_image", "agentserver:7.7"));
            rt.rmSweeper.autoscaleOnce();
            Map<String, Object> specBefore = rt.k8s.deployedSpecs.get(rt.k8s.deployedSpecs.size() - 1);
            // When refreshed and rebuilt
            rt.configStore.configRefresh();
            rt.rmSweeper.autoscaleOnce();
            // Then the rebuild deploys exactly the cached spec (configuration unchanged)
            Map<String, String> cfg = rt.rmState.loadScopeConfig(SCOPE);
            Map<String, Object> last = rt.k8s.deployedSpecs.get(rt.k8s.deployedSpecs.size() - 1);
            JsonNode deployed = JSON.valueToTree(last);
            assertThat((Object) deployed).isEqualTo(JSON.readTree(cfg.get("pod_spec_json")));
            assertThat(last).isEqualTo(specBefore);
        }
    }

    @Test
    void r5_refreshSerialized_untilSunsetDone() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given
            rt.seedTemplate(map("min_idle_pods", 1, "session_ttl", 1, "pod_ttl", 1));
            rt.rmSweeper.autoscaleOnce(); // P1 (gen "")
            String p1 = rt.rmState.allPodIds().get(0);
            Map<String, Object> r1 = rt.configStore.configRefresh(); // gen 1: P1 sunset
            rt.rmSweeper.autoscaleOnce(); // P2 (gen 1)
            assertThat(r1).containsEntry("generations", Map.of(SCOPE, 1));
            // When refreshed again while P1 (gen behind) is not reclaimed -> 409 with zero side effects
            assertThatThrownBy(() -> rt.configStore.configRefresh())
                .isInstanceOf(ConfigSyncBusy.class).hasMessageContaining("pending reclaim");
            assertThat(rt.rmState.loadScopeConfig(SCOPE).get("generation")).isEqualTo("1");
            assertThat(rt.genBumps).containsExactly(SCOPE);
            // Then after natural reclaim the gate opens: gen 2
            IntegrationRuntime.sleep(1200);
            rt.rmSweeper.reclaimOnce();
            assertThat(rt.rmState.allPodIds()).doesNotContain(p1);
            Map<String, Object> r2 = rt.configStore.configRefresh();
            assertThat(r2).containsEntry("generations", Map.of(SCOPE, 2));
            assertThat(rt.genBumps).containsExactly(SCOPE, SCOPE);
        }
    }

    @Test
    void r6_reclaimStale_afterDrainWithoutAging() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given pod_ttl=60 far from reached and an old-generation idle pod after the drain window
            rt.seedTemplate(map("min_idle_pods", 1, "session_ttl", 1, "pod_ttl", 60));
            rt.route("sess_1");
            rt.configStore.configRefresh();
            String oldPod = rt.naturalIdle(1600);
            // When
            rt.rmSweeper.reclaimOnce();
            // Then reclaimed in the same tick
            assertThat(rt.rmState.allPodIds()).doesNotContain(oldPod);
        }
    }

    @Test
    void r7_reclaimWarmOverflow_stillAges() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given two current-version pods (pc=1) turned idle naturally
            rt.seedTemplate(map("min_idle_pods", 1, "pod_concurrency", 1, "session_ttl", 1, "pod_ttl", 2));
            rt.route("sess_a");
            rt.route("sess_b");
            IntegrationRuntime.sleep(1600);
            rt.smSweeper.sweepOnce();
            IntegrationRuntime.await(() -> rt.rmState.idlePods(SCOPE).size() >= 2, 2000);
            Set<String> both = new HashSet<>(rt.rmState.allPodIds());
            assertThat(both).hasSize(2);
            // When reclaimed before pod_ttl -> both stay (floor + anti-jitter)
            rt.rmSweeper.reclaimOnce();
            assertThat(new HashSet<>(rt.rmState.allPodIds())).isEqualTo(both);
            // Then after pod_ttl the overflow goes, the floor stays
            IntegrationRuntime.sleep(2200);
            rt.rmSweeper.reclaimOnce();
            assertThat(new HashSet<>(rt.rmState.allPodIds())).hasSize(1);
        }
    }

    @Test
    void r8_refreshGate_busyLaggedPodInCandidates_notBlocking() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given
            rt.seedTemplate(map("min_idle_pods", 1, "session_ttl", 1, "pod_ttl", 60));
            String pod = (String) rt.route("sess_1").get("pod_id");
            Map<String, Object> r = rt.configStore.configRefresh(); // gen 1: full soft removal + drain stamp
            assertThat(r).containsEntry("generations", Map.of(SCOPE, 1));
            // Race: a concurrent follower reuse REGISTERs the old pod back into the candidates (real API)
            String url = rt.smState.podSseUrl(SCOPE, pod);
            String ver = rt.smState.podDeployVer(SCOPE, pod);
            rt.smState.registerPod(SCOPE, pod, url, ver);
            assertThat(rt.smState.scopePodIds(SCOPE)).contains(pod);
            // When refreshed again: a member of the set does not block
            Map<String, Object> r2 = rt.configStore.configRefresh();
            assertThat(r2).containsEntry("generations", Map.of(SCOPE, 2));
            // Then self-healing: soft removal takes it out -> reconcile releases it to idle
            rt.rmSweeper.reconcileOnce();
            // inside the drain window (< session_ttl): stale pods are not reclaimed yet
            rt.rmSweeper.reclaimOnce();
            assertThat(rt.rmState.allPodIds()).contains(pod);
            // past the window -> reclaimed, the drain epoch ends
            IntegrationRuntime.sleep(1200);
            rt.rmSweeper.reclaimOnce();
            assertThat(rt.rmState.allPodIds()).doesNotContain(pod);
            assertThat(rt.rmState.drainUntil(SCOPE)).isEmpty();
        }
    }
}
