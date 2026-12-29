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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.openjiuwen.agentruntime.resourcemanager.Orchestrator;
import com.openjiuwen.agentruntime.resourcemanager.PodInfo;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;
import com.openjiuwen.agentruntime.sessionmanager.SessionOrchestrator;
import com.openjiuwen.agentruntime.sessionmanager.SessionOrchestratorTestHooks;
import com.openjiuwen.agentruntime.sessionmanager.Template;

/**
 * Port of tests/integration/test_corner_cases.py.
 *
 * <p>Branch coverage / corner cases: SM orchestration (parameter validation, routing right after a pod cleanup,
 * scope affinity hold, SM/RM drift mapped to NO_POD_AVAILABLE, touch falling back to the default TTL); RM
 * (idempotent acquire replay, waiting out another replica's deploy lock, reclaim of the excess only, autoscale
 * capped at max_pods, missing pod_spec skipped, watch without pod_ip / sse_port); config layer (index first-fit
 * matrix, disabled template residue, removed template). The {@code normalize_phase} matrix is ported in
 * {@code resourcemanager.K8sTest}.
 *
 * @since 2026-12-18
 */
class CornerCasesTest {
    // ---------------------------------------------------------------- SM orchestration branches

    @Test
    void routeAndTouch_missingOrBadParams_invalidParams() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given
            rt.seedTemplate(Map.of());
            SessionOrchestrator orch = rt.orchestrator;
            // When / Then: any of session/group/bot/user empty -> InvalidParams (400)
            assertThatThrownBy(() -> orch.route("r1", "", "grp", "bot", "u")).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> orch.route("r2", "s", "", "bot", "u")).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> orch.route("r3", "s", "grp", "", "u")).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> orch.route("r4", "s", "grp", "bot", "")).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> orch.touch("")).isInstanceOf(InvalidParams.class);
            // session_id goes into key names: braces break the Redis Cluster hash tag -> rejected
            assertThatThrownBy(() -> orch.route("r5", "s{bad", "grp", "bot", "u"))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("must not contain");
            assertThatThrownBy(() -> orch.touch("s}bad"))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("must not contain");
        }
    }

    @Test
    void route_afterPodDeathCleanup_deploysNewPod() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a pod cleaned atomically by notify_pod_dead
            rt.seedTemplate(Map.of());
            Map<String, Object> first = rt.route("sess_1");
            rt.smFacade.notifyPodDead((String) first.get("pod_id"));
            // When
            Map<String, Object> second = rt.route("sess_2");
            // Then arbitration reruns -> need_acquire -> a new pod
            assertThat(second.get("pod_id")).isNotEqualTo(first.get("pod_id"));
            assertThat(rt.smState.scopePodIds(SCOPE)).containsExactly((String) second.get("pod_id"));
        }
    }

    @Test
    void route_sessionResolvesToOtherScope_keepsActiveBinding() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a group-specific scope (index 0) ahead of the catch-all
            rt.seedTemplate(Map.of());
            rt.configStore.configSync(splitSyncPayload(
                List.of(map("template_id", "tpl-1", "agent_image", "agentserver:1.0", "namespace", "default")),
                List.of(scope("scope-ga", 0, "tpl-1", "group_id in ('ga')"), scope(SCOPE, 100, "tpl-1", ""))));
            // When the same session resolves differently on its second route
            Map<String, Object> first = rt.route("sess_1", "grp", "req-move-1");
            Map<String, Object> second = rt.route("sess_1", "ga", "req-move-2");
            // Then affinity holds (no migration of a live binding)
            assertThat(second.get("pod_id")).isEqualTo(first.get("pod_id"));
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isEqualTo(1L);
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions("scope-ga"))).isZero();
            assertThat(rt.redis.opsForHash().get(rt.smState.k().session("sess_1"), "scope_id")).isEqualTo(SCOPE);
        }
    }

    @Test
    void route_rmDriftAtMaxPods_noPodAvailable() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given cc=4/pc=2 (max_pods=2) and pod_1 full
            rt.seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
            rt.route("s1");
            rt.route("s2");
            Runnable clearCandidates = () -> {
                // SM candidate drift (cleared concurrently): only the zset, the RM pool stays
                for (String pod : rt.smState.scopePodIds(SCOPE)) {
                    rt.redis.opsForZSet().remove(rt.smState.k().scopePods(SCOPE), pod);
                }
            };
            clearCandidates.run();
            rt.route("s3"); // need_acquire -> deploys pod_2
            clearCandidates.run();
            // When / Then: RM pool full (2/2) -> 503 instead of waiting forever
            assertThatThrownBy(() -> rt.route("s4")).isInstanceOf(NoPodAvailable.class);
        }
    }

    @Test
    void touch_sessionTtlFieldMissing_defaultTtl() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a session HASH without session_ttl (abnormal residue)
            rt.seedTemplate(Map.of());
            rt.route("sess_1");
            rt.redis.opsForHash().delete(rt.smState.k().session("sess_1"), "session_ttl");
            long before = Util.nowTs();
            // When
            assertThat(rt.orchestrator.touch("sess_1")).isTrue();
            // Then LUA_TOUCH falls back to default_session_ttl=60
            Double expiry = rt.redis.opsForZSet().score(rt.smState.k().sessionExpiry(), "sess_1");
            assertThat(expiry).isBetween(before + 60.0, Util.nowTs() + 61.0);
        }
    }

    // ---------------------------------------------------------------- RM branches

    @Test
    void acquire_sameRequestIdReplayed_noRedeploy() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given
            rt.seedTemplate(Map.of());
            Template template = rt.configStore.resolve("user", "grp", "bot").getValue();
            // When the same request_id acquires twice
            Map<String, String> first = rt.rmFacade.acquire(SCOPE, template.deploySubset(), template.poolConfig(),
                "acq-1");
            Map<String, String> second = rt.rmFacade.acquire(SCOPE, template.deploySubset(), template.poolConfig(),
                "acq-1");
            // Then the cached result is replayed, zero extra deploys
            assertThat(second.get("pod_id")).isEqualTo(first.get("pod_id"));
            assertThat(rt.k8s.pods).hasSize(1);
        }
    }

    @Test
    void acquire_otherReplicaHoldsDeployLock_waitsAndReuses() throws Exception {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given another replica holds the per-scope deploy lock
            rt.seedTemplate(Map.of());
            Template template = rt.configStore.resolve("user", "grp", "bot").getValue();
            String lockKey = rt.rmState.k().lockDeploy(SCOPE);
            assertThat(rt.redis.opsForValue().setIfAbsent(lockKey, "other-replica", Duration.ofSeconds(30)))
                .isTrue();
            CompletableFuture<Void> other = CompletableFuture.runAsync(() -> {
                IntegrationRuntime.sleep(600);
                rt.rmState.registerPod("pod-other", SCOPE, "http://10.42.0.9:8080/sse", "10.42.0.9", "default",
                    Orchestrator.deployVer(template.deploySubset()), "other-token", true, Util.nowTs());
                rt.redis.delete(lockKey);
            });
            // When
            Map<String, String> result = rt.rmFacade.acquire(SCOPE, template.deploySubset(), template.poolConfig(),
                "acq-busy");
            other.get(10, TimeUnit.SECONDS);
            // Then the other replica's warm pod is reused, no deploy, no placeholder left
            assertThat(result).containsEntry("pod_id", "pod-other");
            assertThat(rt.k8s.pods).isEmpty();
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
        }
    }

    @Test
    void reclaim_idleAboveMinIdle_keepsOldestRecyclesExcess() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given three aged idle pods and min_idle=1
            long now = Util.nowTs();
            rt.rmState.saveScopeConfig(SCOPE, map("min_idle_pods", 1, "max_pods", 5, "pod_ttl", 10,
                "deploy_ver", "v1", "pod_spec_json", "{}"));
            List<String> pods = List.of("pod-old", "pod-mid", "pod-new");
            for (int i = 0; i < pods.size(); i++) {
                String pod = pods.get(i);
                rt.rmState.registerPod(pod, SCOPE, "http://" + pod + ":8080/sse", "10.42.0." + i, "default", "v1",
                    "t" + i, true, now);
                rt.redis.opsForValue().set(rt.rmState.k().podIdleSince(pod), String.valueOf(now - 100 + i * 10));
            }
            // When
            rt.rmSweeper.reclaimOnce();
            // Then the earliest idle one stays as the warm floor
            assertThat(rt.rmState.idlePods(SCOPE)).containsExactly("pod-old");
            assertThat(Set.copyOf(rt.k8s.deleted)).isEqualTo(Set.of("pod-mid", "pod-new"));
            assertThat(rt.rmState.podCount(SCOPE)).isEqualTo(1);
        }
    }

    @Test
    void autoscale_minIdleAboveMaxPods_stopsAtMaxPods() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given min_idle=2 but max_pods=2 and one pod in use
            rt.seedTemplate(map("scope_concurrency", 2, "pod_concurrency", 1, "min_idle_pods", 2));
            rt.route("sess_1");
            // When
            rt.rmSweeper.autoscaleOnce(); // one warm pod -> pool full
            rt.rmSweeper.autoscaleOnce(); // max_pods reached -> nothing more
            // Then
            assertThat(rt.rmState.idlePods(SCOPE)).hasSize(1);
            assertThat(rt.rmState.podCount(SCOPE)).isEqualTo(2);
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
        }
    }

    @Test
    void autoscale_brokenPodSpec_skipped() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a corrupt pod_spec_json
            rt.rmState.saveScopeConfig(SCOPE, map("min_idle_pods", 1, "max_pods", 2, "pod_ttl", 300,
                "deploy_ver", "v1", "pod_spec_json", "{not-json"));
            // When
            rt.rmSweeper.autoscaleOnce();
            // Then no raise, no deploy
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
            assertThat(rt.k8s.pods).isEmpty();
        }
    }

    @Test
    void watch_noIpOrNoPort_skipsHealthProbe() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given a scope config without sse_port and pods without ip / with an unhealthy ip
            rt.rmState.saveScopeConfig(SCOPE, map("min_idle_pods", 0, "max_pods", 5, "pod_ttl", 300,
                "deploy_ver", "v1", "pod_spec_json", "{}"));
            for (String[] podIp : new String[][] {{"pod-noip", ""}, {"pod-noport", "10.42.0.1"}}) {
                rt.rmState.registerPod(podIp[0], SCOPE, "http://" + podIp[1] + ":8080/sse", podIp[1], "default",
                    "v1", podIp[0], false, Util.nowTs());
                rt.k8s.pods.put(List.of("default", podIp[0]),
                    new PodInfo(podIp[0], "default", "Running", true, podIp[1], null, ""));
            }
            rt.k8s.unhealthyPods.add("10.42.0.1");
            // When
            rt.rmSweeper.watchOnce();
            // Then nobody is killed by mistake
            assertThat(Set.copyOf(rt.rmState.allPodIds())).isEqualTo(Set.of("pod-noip", "pod-noport"));
        }
    }

    // ---------------------------------------------------------------- config layer

    @Test
    void resolve_indexPriority_firstFitMatrix() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given vip (index 0) / ban (index 10) / catch-all (index 100)
            rt.configStore.configSync(splitSyncPayload(
                List.of(
                    map("template_id", "tpl-vip", "agent_image", "a:vip", "namespace", "default", "session_ttl", 61),
                    map("template_id", "tpl-ban", "agent_image", "a:ban", "namespace", "default", "session_ttl", 62),
                    map("template_id", "tpl-fb", "agent_image", "a:fb", "namespace", "default", "session_ttl", 63)),
                List.of(
                    scope("s-vip", 0, "tpl-vip",
                        "user_id in ('u-admin') and group_id in ('gg') and bot_id not in ('bb-banned')"),
                    scope("s-ban", 10, "tpl-ban", "group_id in ('gg') and user_id not in ('u-banned')"),
                    scope("s-fb", 100, "tpl-fb", ""))));
            // When / Then
            assertThat(hit(rt, "u-admin", "gg", "bb")).isEqualTo(List.of("s-vip", "tpl-vip"));
            assertThat(hit(rt, "u-admin", "gg", "bb-banned")).isEqualTo(List.of("s-ban", "tpl-ban"));
            assertThat(hit(rt, "u-banned", "gg", "bb")).isEqualTo(List.of("s-fb", "tpl-fb"));
            assertThat(hit(rt, "u-x", "gx", "bx")).isEqualTo(List.of("s-fb", "tpl-fb"));
        }
    }

    private static List<String> hit(IntegrationRuntime rt, String user, String group, String bot) {
        Map.Entry<String, Template> resolved = rt.configStore.resolve(user, group, bot);
        return List.of(resolved.getKey(), resolved.getValue().templateId());
    }

    @Test
    void configSync_disabledTemplateResidue_treatedAsAbsent() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            List<Map<String, Object>> templates = List.of(
                map("template_id", "tpl-off", "agent_image", "a:off", "namespace", "default", "enabled", false),
                map("template_id", "tpl-ok", "agent_image", "a:ok", "namespace", "default"));
            // When a scope references the disabled template -> 400
            assertThatThrownBy(() -> rt.configStore.configSync(splitSyncPayload(templates,
                List.of(scope("s-off", 0, "tpl-off", ""), scope("s-ok", 100, "tpl-ok", "")))))
                .isInstanceOf(InvalidParams.class).hasMessageContaining("references unknown template");
            // When nothing references it -> dropped, sync ok
            Map<String, Object> result = rt.configStore.configSync(splitSyncPayload(templates,
                List.of(scope("s-ok", 100, "tpl-ok", ""))));
            // Then
            assertThat(result).containsEntry("ok", true);
            assertThat(hit(rt, "u", "g", "b")).isEqualTo(List.of("s-ok", "tpl-ok"));
        }
    }

    @Test
    void configSync_templateAndScopeRemoved_routeConfigNotFound() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given
            rt.seedTemplate(Map.of());
            rt.route("sess_1");
            // When the full push removes everything
            Map<String, Object> result = rt.configStore.configSync(
                map("containers", List.of(), "templates", List.of(), "scopes", List.of()));
            // Then
            assertThat(result).containsEntry("templates_deleted", 1).containsEntry("scopes_deleted", 1);
            assertThatThrownBy(() -> rt.orchestrator.route("r-after-del", "sess_2", "grp", "bot", "u"))
                .isInstanceOf(ConfigNotFound.class);
        }
    }

    @Test
    void route_acquireSlowerThanTotalBudget_noPodAvailableBudget() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given ready_timeout=1 and ROUTE_BUDGET_MARGIN_SEC patched to 0 (as the Python test monkeypatches it):
            // total budget = 1.0 s, and the acquire takes 1.3 s
            rt.seedTemplate(map("scope_concurrency", 1, "pod_concurrency", 1, "max_pods", 2, "ready_timeout", 1));
            ResourceManagerFacade slow = spy(rt.rmFacade);
            doAnswer(inv -> {
                IntegrationRuntime.sleep(1300);
                return inv.callRealMethod();
            }).when(slow).acquire(anyString(), anyMap(), anyMap(), any());
            SessionOrchestrator orch = rt.newOrchestrator(slow);
            SessionOrchestratorTestHooks.setRouteBudgetMarginSec(orch, 0.0);
            // When / Then: the next loop round fails immediately (coarse NO_POD_AVAILABLE)
            assertThatThrownBy(() -> orch.route("req-sess-budget", "sess-budget", "grp", "bot", "user"))
                .isInstanceOf(NoPodAvailable.class).hasMessageContaining("budget");
            // The acquire result still exists (a retry with the same request_id replays it)
            assertThat(rt.rmState.podCount(SCOPE)).isEqualTo(1);
        }
    }
}
