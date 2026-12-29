/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agentruntime.Main;
import com.openjiuwen.agentruntime.sessionmanager.Template;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Port of agent_runtime/tests/resource_manager/test_rm_business.py.
 *
 * <p>RM business layer (M5): watch dead Pod (J) / health probe (N) / orphan reconcile (L) / cleanup /
 * update_pool_config / generation / decision trace logs, driven by the programmable FakeK8s.
 *
 * @since 2026-12-18
 */
class RmBusinessTest {

    /** Same as the scope seeded by {@link RmRuntime#seedTemplate} (route lands in it). */
    private static final String SCOPE = "scope-main";

    @TempDir
    Path tmp;

    private RmRuntime runtime;

    @BeforeEach
    void setUp() {
        runtime = RmRuntime.start(tmp);
    }

    @AfterEach
    void tearDown() {
        runtime.close();
    }

    /** Routes one session through the real acquire chain; returns the pod_id. */
    private String deployOne() {
        return (String) runtime.route("sess_1").get("pod_id");
    }

    private static long nowTs() {
        return Instant.now().getEpochSecond();
    }

    private static Map<String, Object> pool(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    private Set<String> allPods() {
        return new HashSet<>(runtime.rmState.allPodIds());
    }

    // ---------------------------------------------------------------- scenario J: dead Pod detection

    @Test
    void watchOnce_deadPod_purgedAndSmNotified() {
        // Given a routed Pod judged dead (Failed)
        runtime.seedTemplate();
        String podId = deployOne();
        runtime.k8s.deadPods.add(podId);

        // When
        runtime.rmSweeper.watchOnce();

        // Then K8s delete + PURGE + notify_pod_dead (SM cleansing of session + registration)
        assertThat(runtime.k8s.deleted).contains(podId);
        assertThat(runtime.rmState.allPodIds()).doesNotContain(podId);
        assertThat(runtime.smState.registeredPods()).isEmpty();
        assertThat(runtime.redis.hasKey(runtime.smState.k().session("sess_1"))).isFalse();
    }

    @Test
    void watchOnce_healthyPod_kept() {
        // Given
        runtime.seedTemplate();
        String podId = deployOne();
        // When
        runtime.rmSweeper.watchOnce();
        // Then
        assertThat(runtime.rmState.allPodIds()).contains(podId);
    }

    // ---------------------------------------------------------------- scenario N: half-dead Pod

    @Test
    void watchOnce_twoConsecutiveProbeFailures_judgedHalfDead() {
        // Given an unhealthy Pod IP
        runtime.seedTemplate();
        String podId = deployOne();
        runtime.k8s.unhealthyPods.add(runtime.rmState.podInfo(podId).get("pod_ip"));

        // When the first probe fails: counted, not cleaned (guards against jitter)
        runtime.rmSweeper.watchOnce();

        // Then
        assertThat(runtime.rmState.allPodIds()).contains(podId);
        String fails = runtime.redis.opsForValue().get(runtime.rmState.k.podHealthFails(podId));
        assertThat(fails).isNotNull();
        assertThat(Integer.parseInt(fails)).isEqualTo(1);

        // When the second probe fails: half dead -> cleaned
        runtime.rmSweeper.watchOnce();

        // Then
        assertThat(runtime.rmState.allPodIds()).doesNotContain(podId);
        assertThat(runtime.k8s.deleted).contains(podId);
    }

    @Test
    void watchOnce_probeRecovers_counterReset() {
        // Given one recorded failure and a healthy Pod
        runtime.seedTemplate();
        String podId = deployOne();
        String podIp = runtime.rmState.podInfo(podId).get("pod_ip");
        runtime.rmState.bumpHealthFail(podId);
        runtime.k8s.unhealthyPods.remove(podIp);

        // When
        runtime.rmSweeper.watchOnce();

        // Then the counter is cleared, no action
        assertThat(runtime.redis.hasKey(runtime.rmState.k.podHealthFails(podId))).isFalse();
        assertThat(runtime.rmState.allPodIds()).contains(podId);
    }

    // ---------------------------------------------------------------- scenario L: orphan reconcile

    @Test
    void reconcileOnce_stalePod_movedToIdleThenReclaimed() {
        // Given RM holds a Pod that SM already ZREMed (idle_consider lost)
        runtime.seedTemplate(pool("pod_ttl", 50));
        String podId = deployOne();
        runtime.smState.evict("sess_1");
        assertThat(runtime.smState.sweepIdleNotify(SCOPE, podId)).isTrue();

        // When
        runtime.rmSweeper.reconcileOnce();

        // Then it is moved to idle
        assertThat(runtime.rmState.idlePods(SCOPE)).contains(podId);
        // When idle_since moves past pod_ttl -> reclaim collects it
        runtime.redis.opsForValue().set(runtime.rmState.k.podIdleSince(podId), String.valueOf(nowTs() - 51));
        runtime.rmSweeper.reclaimOnce();
        // Then
        assertThat(runtime.rmState.allPodIds()).doesNotContain(podId);
    }

    @Test
    void reconcileOnce_activePod_untouched() {
        // Given sess_1 active, the candidate set contains the Pod
        runtime.seedTemplate();
        String podId = deployOne();
        // When
        runtime.rmSweeper.reconcileOnce();
        // Then it is not misjudged stale
        assertThat(runtime.rmState.idlePods(SCOPE)).doesNotContain(podId);
        assertThat(runtime.rmState.allPodIds()).contains(podId);
    }

    @Test
    void reconcileOnce_podAbsentInK8s_purgedAndNotified() {
        // Given a Pod deleted physically behind RM's back (missed report)
        runtime.seedTemplate();
        String podId = deployOne();
        runtime.k8s.delete(podId, "default");
        // When
        runtime.rmSweeper.reconcileOnce();
        // Then PURGE + notify (watch backstop)
        assertThat(runtime.rmState.allPodIds()).doesNotContain(podId);
        assertThat(runtime.smState.registeredPods()).isEmpty();
    }

    // ---------------------------------------------------------------- cleanup

    @Test
    void cleanup_byLabelSelector_deletesPodsButKeepsRedisState() {
        // Given one routed Pod + one warm standby
        runtime.seedTemplate(pool("min_idle_pods", 1));
        deployOne();
        runtime.rmSweeper.autoscaleOnce();
        Set<String> podsBefore = allPods();
        assertThat(podsBefore).hasSize(2);

        // When
        int cleaned;
        List<String> messages;
        try (RmLogCapture logs = RmLogCapture.atInfo()) {
            cleaned = runtime.rmFacade.cleanup();
            messages = logs.messages();
        }

        // Then both are deleted with a per-Pod trace
        assertThat(cleaned).isEqualTo(2);
        assertThat(new HashSet<>(runtime.k8s.deleted)).isEqualTo(podsBefore);
        assertThat(messages.stream().filter(m -> m.contains("cleanup deleted pod"))).hasSize(2);
        // And the Redis orchestration state is untouched (watch/reconcile clean it up)
        assertThat(allPods()).isEqualTo(podsBefore);
        runtime.rmSweeper.reconcileOnce();
        assertThat(runtime.rmState.allPodIds()).isEmpty();
        // And autoscale rebuilds the warm standby afterwards (min_idle=1)
        runtime.rmSweeper.autoscaleOnce();
        assertThat(runtime.rmState.idlePods(SCOPE)).hasSize(1);
    }

    /** Python {@code _ApiError}: simulates kubernetes_asyncio.ApiException (only the status attribute). */
    static final class ApiError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final int status;

        ApiError(int status) {
            super("status=" + status);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /** Python {@code _ListBoomK8s}: list_pods raises by status, everything else is the FakeK8s. */
    static final class ListBoomK8s extends FakeK8sPodClient {
        private final int status;

        ListBoomK8s(int status) {
            this.status = status;
        }

        @Override
        public List<PodInfo> listPods(String namespace, String labelSelector) {
            throw new ApiError(status);
        }
    }

    @Test
    void followLeader_waiting_logsProgressAndReuse() throws Exception {
        // Given the leader holds the deploy lock and a fast follower cadence
        runtime.seedTemplate();
        runtime.rmOrchestrator.deployWaitOnBusy = 0.01;
        runtime.rmOrchestrator.followerProgressLogSec = 0;
        String lockKey = runtime.rmState.k.lockDeploy(SCOPE);
        assertThat(runtime.rmState.tryLock(lockKey, 60, "leader-token")).isTrue();

        try (RmLogCapture logs = RmLogCapture.atInfo()) {
            // When a follower waits and the leader registers a new Pod midway
            CompletableFuture<Map<String, String>> task = runAsync(() -> runtime.rmOrchestrator.followLeader(
                SCOPE, Map.of("ready_timeout", 5), Map.of("pod_concurrency", 2), "req-fp"));
            Thread.sleep(50);
            runtime.rmState.registerPod("leader-pod", SCOPE, "http://1.2.3.4:8080/sse", "1.2.3.4", "default",
                "v1", "tok", false, nowTs(), 8080, "/health", false);
            Map<String, String> result = task.get(5, TimeUnit.SECONDS);

            // Then the follower reuses the leader Pod with progress + reuse lines at INFO
            assertThat(result.get("pod_id")).isEqualTo("leader-pod");
            List<String> messages = logs.messages();
            List<String> progress = messages.stream().filter(m -> m.contains("follower still waiting"))
                .collect(Collectors.toList());
            assertThat(progress).isNotEmpty();
            assertThat(progress.get(0)).contains("follower=req-fp");
            assertThat(messages).anyMatch(m -> m.contains("acquire follower reuses leader pod"));
        }
    }

    @Test
    void acquire_followerTakesOverWarmPod_popsIdlePool() throws Exception {
        // Given (production timing) the leader (= autoscale) holds the deploy lock; sc=3/pc=2 -> max_pods=2
        runtime.seedTemplate(pool("min_idle_pods", 1));
        runtime.rmOrchestrator.deployWaitOnBusy = 0.01;
        Map<String, String> cfg = runtime.rmState.loadScopeConfig(SCOPE);
        String lockKey = runtime.rmState.k.lockDeploy(SCOPE);
        assertThat(runtime.rmState.tryLock(lockKey, 60, "leader-token")).isTrue();
        CompletableFuture<Map<String, String>> task = runAsync(() -> runtime.rmOrchestrator.acquire(
            SCOPE, Map.of("ready_timeout", 5), Map.of("pod_concurrency", 2), "req-pop"));
        Thread.sleep(50);

        // When the leader registers a warm standby (idle_flag=True, like autoscale)
        runtime.rmState.registerPod("leader-pod", SCOPE, "http://1.2.3.4:8080/sse", "1.2.3.4", "default",
            cfg.getOrDefault("deploy_ver", ""), "tok", true, nowTs(), 8080, "/health", false);
        Map<String, String> result = task.get(5, TimeUnit.SECONDS);

        // Then the follower took it over and busy accounting popped it from the idle pool + idle_since
        assertThat(result.get("pod_id")).isEqualTo("leader-pod");
        assertThat(runtime.rmState.idlePods(SCOPE)).isEmpty();
        assertThat(runtime.redis.hasKey(runtime.rmState.k.podIdleSince("leader-pod"))).isFalse();

        // When the leader finishes and autoscale runs
        runtime.rmState.unlock(lockKey, "leader-token");
        runtime.rmSweeper.autoscaleOnce();

        // Then the busy Pod does not count as warm -> one new warm standby is added
        List<String> idle = runtime.rmState.idlePods(SCOPE);
        assertThat(idle).hasSize(1);
        assertThat(idle.get(0)).isNotEqualTo("leader-pod");
    }

    @Test
    void cleanup_namespaceMissing_returnsZero() {
        // Given list_pods answering 404 (namespace does not exist)
        ResourceManagerFacade facade = new ResourceManagerFacade(
            new ResourceOrchestrator(runtime.rmState, new ListBoomK8s(404)));
        // When / Then tolerated as cleaned=0
        assertThat(facade.cleanup("no-such-ns", null)).isZero();
    }

    @Test
    void cleanup_rbacForbidden_failsFast() {
        // Given list_pods answering 403
        ResourceManagerFacade facade = new ResourceManagerFacade(
            new ResourceOrchestrator(runtime.rmState, new ListBoomK8s(403)));
        // When / Then the error propagates (silently returning zero would hide an RBAC misconfiguration)
        assertThatThrownBy(() -> facade.cleanup("unauthorized-ns", null)).isInstanceOf(ApiError.class);
    }

    // ---------------------------------------------------------------- update_pool_config

    @Test
    void updatePoolConfig_push_overwritesImmediately() {
        // Given an existing scope:config
        runtime.seedTemplate();
        deployOne();

        // When
        runtime.rmFacade.updatePoolConfig(SCOPE, pool("min_idle_pods", 2, "max_pods", 5, "pod_ttl", 120));

        // Then the values are overwritten and autoscale follows min_idle=2 at once
        Map<String, String> cfg = runtime.rmState.loadScopeConfig(SCOPE);
        assertThat(cfg).containsEntry("min_idle_pods", "2").containsEntry("max_pods", "5")
            .containsEntry("pod_ttl", "120");
        runtime.rmSweeper.autoscaleOnce();
        runtime.rmSweeper.autoscaleOnce();
        assertThat(runtime.rmState.idlePods(SCOPE)).hasSize(2);
    }

    @Test
    void updatePoolConfig_withPodSpec_refreshesDeployVer() {
        // Given
        runtime.seedTemplate(pool("agent_image", "agentserver:1.0"));
        deployOne();
        String oldVer = runtime.rmState.loadScopeConfig(SCOPE).get("deploy_ver");
        Template newTemplate = Template.fromKwargs(Map.of("template_id", "tpl-1",
            "main_container", Map.of("name", "agent", "image", "agentserver:9.0")));

        // When a class-A push carries the pod_spec
        runtime.rmFacade.updatePoolConfig(SCOPE, pool("min_idle_pods", 0, "max_pods", 2, "pod_ttl", 300),
            newTemplate.deploySubset());

        // Then RM caches the new deploy_ver + new deploy fields
        Map<String, String> cfg = runtime.rmState.loadScopeConfig(SCOPE);
        assertThat(cfg.get("deploy_ver")).isNotEqualTo(oldVer);
        assertThat(cfg.get("pod_spec_json")).contains("agentserver:9.0");
    }

    // ------------------------------------------- empty-shell reclaim of retired scopes (2026-11)

    @Test
    void reconcileOnce_retiredScopeDrained_forgotten() {
        // Given a scope with a Pod
        runtime.seedTemplate();
        deployOne();
        assertThat(runtime.rmState.knownScopeIds()).contains(SCOPE);

        // When the retirement push arrives (payload shape of spread 3: min_idle=0 + retired)
        runtime.rmFacade.updatePoolConfig(SCOPE,
            pool("min_idle_pods", 0, "max_pods", 2, "pod_ttl", 300, "retired", 1));
        assertThat(runtime.rmState.loadScopeConfig(SCOPE)).containsEntry("retired", "1");

        // Then a Pod still in the pool keeps the scope (sessions are still served on it)
        runtime.rmSweeper.reconcileOnce();
        assertThat(runtime.rmState.knownScopeIds()).contains(SCOPE);

        // When drained
        for (String podId : runtime.rmState.podIds(SCOPE)) {
            runtime.rmState.purge(podId);
        }
        runtime.rmSweeper.reconcileOnce();

        // Then it is forgotten
        assertThat(runtime.rmState.knownScopeIds()).isEmpty();
        assertThat(runtime.rmState.loadScopeConfig(SCOPE)).isEmpty();
    }

    @Test
    void reconcileOnce_activeScopeWithZeroMinIdle_neverForgotten() {
        // Given an on-demand scope in effect (min_idle=0, zero Pods at rest)
        runtime.seedTemplate();
        runtime.rmFacade.updatePoolConfig(SCOPE, pool("min_idle_pods", 0, "max_pods", 2, "pod_ttl", 300));
        assertThat(runtime.rmState.loadScopeConfig(SCOPE)).containsEntry("retired", "0");

        // When
        runtime.rmSweeper.reconcileOnce();

        // Then it is kept (the criterion is the retired flag, not min_idle==0) and can still cold start
        assertThat(runtime.rmState.knownScopeIds()).contains(SCOPE);
        assertThat((String) runtime.route("sess_cold").get("pod_id")).isNotEmpty();
    }

    @Test
    void updatePoolConfig_revivalPush_clearsRetiredFlag() {
        // Given a retired scope
        runtime.seedTemplate();
        runtime.rmFacade.updatePoolConfig(SCOPE, pool("min_idle_pods", 0, "retired", 1));
        // When the revival push (spread 1) arrives
        runtime.rmFacade.updatePoolConfig(SCOPE, pool("min_idle_pods", 1));
        // Then retired=0 and the next reconcile keeps it
        assertThat(runtime.rmState.loadScopeConfig(SCOPE)).containsEntry("retired", "0");
        runtime.rmSweeper.reconcileOnce();
        assertThat(runtime.rmState.knownScopeIds()).contains(SCOPE);
    }

    // ------------------------------------------- tick lock leases (2026-11 production incident)

    @Test
    void tickLockTtls_coverTickTimeouts_sameSourceAsMain() {
        // Given the job -> (tick timeout, lock TTL) pairs
        Map<String, int[]> pairs = Map.of(
            "rm_autoscale", new int[] {ResourceSweeper.AUTOSCALE_TICK_TIMEOUT, ResourceSweeper.AUTOSCALE_LOCK_TTL},
            "rm_reclaim", new int[] {ResourceSweeper.RECLAIM_TICK_TIMEOUT, ResourceSweeper.RECLAIM_LOCK_TTL},
            "rm_watch", new int[] {ResourceSweeper.WATCH_TICK_TIMEOUT, ResourceSweeper.WATCH_LOCK_TTL},
            "rm_reconcile", new int[] {ResourceSweeper.RECONCILE_TICK_TIMEOUT, ResourceSweeper.RECONCILE_LOCK_TTL});
        // When / Then each lock TTL exceeds the tick upper bound and main's table does not drift
        pairs.forEach((job, pair) -> {
            assertThat(Main.TICK_TIMEOUTS.get(job)).as(job).isEqualTo(pair[0]);
            assertThat(pair[1]).as(job).isGreaterThan(pair[0]);
        });
    }

    // ---------------------------------------------------------------- generation (scenario M-R)

    @Test
    void bumpGeneration_repeated_monotonicAndNotResetByPush() {
        // Given scope:config exists
        runtime.seedTemplate();
        runtime.route("sess_1");
        // When / Then HINCRBY is monotonic and a config_sync style push does not reset it
        assertThat(runtime.rmFacade.bumpGeneration(SCOPE)).isEqualTo(1);
        assertThat(runtime.rmFacade.bumpGeneration(SCOPE)).isEqualTo(2);
        runtime.rmFacade.updatePoolConfig(SCOPE, pool("min_idle_pods", 1, "max_pods", 5, "pod_ttl", 120));
        assertThat(runtime.rmState.loadScopeConfig(SCOPE)).containsEntry("generation", "2");
        assertThat(runtime.rmFacade.bumpGeneration(SCOPE)).isEqualTo(3);
    }

    @Test
    void register_afterBump_stampsCurrentGeneration() {
        // Given a warm Pod registered without any generation
        runtime.seedTemplate(pool("min_idle_pods", 1));
        runtime.rmSweeper.autoscaleOnce();
        List<String> idle = runtime.rmState.idlePods(SCOPE);
        assertThat(idle).hasSize(1);
        assertThat(runtime.rmState.podInfo(idle.get(0))).containsEntry("generation", "");

        // When the generation is bumped and autoscale replenishes (the old one is no longer warm)
        runtime.rmFacade.bumpGeneration(SCOPE);
        runtime.rmSweeper.autoscaleOnce();

        // Then the old Pod keeps "" and the new one carries the new generation
        String cfgGen = runtime.rmState.loadScopeConfig(SCOPE).get("generation");
        Set<String> gens = runtime.rmState.allPodIds().stream()
            .map(p -> runtime.rmState.podInfo(p).get("generation")).collect(Collectors.toSet());
        assertThat(gens).containsExactlyInAnyOrder("", cfgGen);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> cachedPodSpec() {
        return (Map<String, Object>) JsonColumnCodec.loads(
            runtime.rmState.loadScopeConfig(SCOPE).get("pod_spec_json"));
    }

    @Test
    void acquire_matchingGeneration_reusesWarmPod() {
        // Given a warm Pod and no bump
        runtime.seedTemplate(pool("min_idle_pods", 1));
        runtime.rmSweeper.autoscaleOnce();
        List<String> idle = runtime.rmState.idlePods(SCOPE);
        assertThat(idle).hasSize(1);

        // When the same spec acquires
        Map<String, String> result = runtime.rmOrchestrator.acquire(SCOPE, cachedPodSpec(),
            pool("min_idle_pods", 1, "max_pods", 2, "pod_ttl", 300), "req-gen-ok");

        // Then the existing warm Pod is reused without a new deploy
        assertThat(result.get("pod_id")).isEqualTo(idle.get(0));
        assertThat(runtime.k8s.deployedSpecs).hasSize(1);
    }

    @Test
    void acquire_staleGenerationIdlePod_skippedAndNewDeploy() {
        // Given a warm Pod sunset by a generation bump
        runtime.seedTemplate(pool("min_idle_pods", 1));
        runtime.rmSweeper.autoscaleOnce();
        String oldPod = runtime.rmState.idlePods(SCOPE).get(0);
        runtime.rmFacade.bumpGeneration(SCOPE);
        Map<String, String> cfg = runtime.rmState.loadScopeConfig(SCOPE);

        // When the same spec acquires
        Map<String, String> result = runtime.rmOrchestrator.acquire(SCOPE, cachedPodSpec(),
            pool("min_idle_pods", 1, "max_pods", 2, "pod_ttl", 300), "req-gen-stale");

        // Then the old generation is skipped, a new Pod is deployed with the new generation
        assertThat(result.get("pod_id")).isNotEqualTo(oldPod);
        assertThat(runtime.k8s.deployedSpecs).hasSize(2);
        assertThat(runtime.rmState.podInfo(result.get("pod_id")).get("generation"))
            .isEqualTo(cfg.get("generation"));
        // And the old warm Pod bounces back to idle (not consumed), reclaimed by generation later
        assertThat(runtime.rmState.idlePods(SCOPE)).contains(oldPod);
    }

    @Test
    void reclaimOnce_generationSplit_onlyOldGenerationReclaimed() throws InterruptedException {
        // Given an old-generation warm Pod and a new-generation replacement (small TTL ages naturally)
        runtime.seedTemplate(pool("min_idle_pods", 1, "pod_ttl", 1));
        runtime.rmSweeper.autoscaleOnce();
        String oldPod = runtime.rmState.idlePods(SCOPE).get(0);
        runtime.rmFacade.bumpGeneration(SCOPE);
        runtime.rmSweeper.autoscaleOnce();
        List<String> newPods = runtime.rmState.allPodIds().stream().filter(p -> !p.equals(oldPod))
            .collect(Collectors.toList());
        assertThat(newPods).hasSize(1);

        // When pod_ttl=1 really passes and reclaim runs
        Thread.sleep(1200);
        runtime.rmSweeper.reclaimOnce();

        // Then only the old generation is reclaimed; the new warm Pod is protected by the floor
        assertThat(runtime.rmState.allPodIds()).doesNotContain(oldPod).contains(newPods.get(0));
        assertThat(runtime.k8s.deleted).contains(oldPod);
    }

    // ---------------------------------------------------------------- decision trace logs

    @Test
    void autoscaleOnce_decisionChanges_loggedOnlyOnChange() {
        // Given
        runtime.seedTemplate(pool("min_idle_pods", 1));
        List<String> lines;
        try (RmLogCapture logs = RmLogCapture.atInfo()) {
            // When: first tick -> deployed; then skip_warm (change); then steady state (no output)
            runtime.rmSweeper.autoscaleOnce();
            runtime.rmSweeper.autoscaleOnce();
            runtime.rmSweeper.autoscaleOnce();
            lines = logs.messages().stream().filter(m -> m.contains("autoscale decision"))
                .collect(Collectors.toList());
        }
        // Then
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).contains("deployed").contains("min_idle=1");
        assertThat(lines.get(1)).contains("skip_warm").contains("warm=1");
    }

    @Test
    void reclaimOnce_pendingExcess_loggedThenConverges() {
        // Given an empty Pod moved to the idle pool
        runtime.seedTemplate(pool("pod_ttl", 50));
        String podId = deployOne();
        runtime.smState.evict("sess_1");
        runtime.smState.sweepIdleNotify(SCOPE, podId);
        runtime.rmSweeper.reconcileOnce();

        // When reclaim runs before the Pod is aged
        List<String> lines;
        try (RmLogCapture logs = RmLogCapture.atInfo()) {
            runtime.rmSweeper.reclaimOnce();
            lines = logs.messages().stream().filter(m -> m.contains("reclaim pending"))
                .collect(Collectors.toList());
        }
        // Then one pending line carries pod_ttl/age
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).contains("excess=1").contains("pending=1").contains("pod_ttl=50");

        // When aged past pod_ttl: reclaimed, then the empty pool converges to excess=0
        runtime.redis.opsForValue().set(runtime.rmState.k.podIdleSince(podId), String.valueOf(nowTs() - 51));
        List<String> messages;
        try (RmLogCapture logs = RmLogCapture.atInfo()) {
            runtime.rmSweeper.reclaimOnce();
            runtime.rmSweeper.reclaimOnce();
            messages = logs.messages();
        }
        // Then
        assertThat(messages).anyMatch(m -> m.contains("reclaim idle pod"));
        assertThat(messages).anyMatch(m -> m.contains("reclaim pending") && m.contains("excess=0"));
        assertThat(runtime.rmState.allPodIds()).doesNotContain(podId);
    }

    /** Python {@code asyncio.create_task}: runs the call on its own named thread. */
    private static <T> CompletableFuture<T> runAsync(java.util.function.Supplier<T> call) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try {
                future.complete(call.get());
            } catch (RuntimeException exc) {
                future.completeExceptionally(exc);
            }
        }, "rm-business-task");
        worker.setDaemon(true);
        worker.start();
        return future;
    }
}
