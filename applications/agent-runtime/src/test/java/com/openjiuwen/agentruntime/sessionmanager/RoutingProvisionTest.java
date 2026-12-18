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
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/**
 * Port of tests/integration/test_routing_provision.py.
 *
 * <p>Routing supply mode (2026-10, AGENT_RUNTIME_DEPLOY_MODE=routing): externally pre-built pods (host domain
 * form) are registered, allocated, judged dead by probing, evicted, adopted again and re-allocated; plus the
 * five version exemptions, the sentinel "full" check, fast failure on an empty pool, cleanup rejection, scope
 * deletion with drop_declared and config_refresh not being blocked by external pods. FakeK8s asserts zero
 * deploy/delete calls throughout (the equivalent of an environment with zero K8s permissions).
 *
 * @since 2026-12-18
 */
class RoutingProvisionTest {
    private static Map<String, Object> entry(String name) {
        return map("name", name, "host", name + ".as-svc.agentserver.svc");
    }

    @SafeVarargs
    private static Map<String, Object> register(SmRuntimeFixture rt, Map<String, Object>... entries) {
        return rt.rmFacade.registerPods(SCOPE, List.of(entries));
    }

    private static long nowTs() {
        return Instant.now().getEpochSecond();
    }

    /**
     * Python {@code asyncio.gather(*[rt.route(...)])} on one event loop over fakeredis. The fakeredis
     * commands complete without suspending the coroutine, so the Python test effectively runs the routes one
     * after another on a single loop thread; a single worker thread reproduces that scheduling. With truly
     * parallel callers both implementations let the losers hit RM max_reached (NoPodAvailable), because RM
     * LUA_ACQUIRE only hands out idle pods (see {@link #route_trulyParallelOnSingleIdlePod_losersFailRetryably()}).
     */
    private static List<Map<String, Object>> concurrentRoutes(SmRuntimeFixture rt, int count) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(count), r -> new Thread(r, "routing-event-loop"));
        try {
            List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String sid = "sess_" + i;
                futures.add(CompletableFuture.supplyAsync(() -> rt.route(sid), pool));
            }
            return futures.stream().map(CompletableFuture::join).toList();
        } finally {
            pool.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Object value) {
        return (List<Map<String, Object>>) value;
    }

    // ---------------------------------------------------------------- registration

    @Test
    void registerPods_probePassAndFail_poolEntryAndPending() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: pod-b fails its probe
            rt.seedTemplate(Map.of());
            rt.k8s.unhealthyPods.add("pod-b.as-svc.agentserver.svc");
            // When
            Map<String, Object> result = register(rt, entry("pod-a"), entry("pod-b"));
            // Then: probe pass -> declared + idle pool, sse_url by host; probe fail -> pending
            assertThat(listOf(result.get("registered"))).extracting(r -> r.get("pod")).containsExactly("pod-a");
            assertThat(listOf(result.get("registered")).get(0).get("pod_sse_url"))
                .isEqualTo("http://pod-a.as-svc.agentserver.svc:8080/sse");
            assertThat(result.get("pending")).isEqualTo(List.of(map("pod", "pod-b", "reason", "probe_failed")));
            assertThat(rt.rmState.declaredNames(SCOPE)).containsExactly("pod-a", "pod-b");
            assertThat(rt.rmState.idlePods(SCOPE)).containsExactly("pod-a");
            Map<String, String> info = rt.rmState.podInfo("pod-a");
            assertThat(info.get("external")).isEqualTo("1");
            assertThat(info.get("pod_ip")).isEqualTo("pod-a.as-svc.agentserver.svc");
            assertThat(info.get("health_path")).isEqualTo("/health");
            assertThat(rt.k8s.deployedSpecs).isEmpty();
            assertThat(rt.k8s.deleted).isEmpty();
        }
    }

    @Test
    void registerPods_alreadyRegistered_isIdempotent() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given
            rt.seedTemplate(Map.of());
            Map<String, Object> first = register(rt, entry("pod-a"));
            assertThat(first.get("already_registered")).isEqualTo(List.of());
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo("pod-a");
            // When
            Map<String, Object> second = register(rt, entry("pod-a"));
            // Then: no replay that would mark the busy pod idle
            assertThat(second.get("already_registered")).isEqualTo(List.of("pod-a"));
            assertThat(second.get("registered")).isEqualTo(List.of());
            assertThat(rt.rmState.idlePods(SCOPE)).isEmpty();
        }
    }

    @Test
    void registerPods_invalidInput_raisesInvalidParams() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing(); SmRuntimeFixture full = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            // When / Then
            assertThatThrownBy(() -> register(rt, map("name", "pod-a"))).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> register(rt, map("host", "h.as-svc"))).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> rt.rmFacade.registerPods(SCOPE, List.of())).isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> register(rt, map("name", "bad{pod}", "host", "h")))
                .isInstanceOf(InvalidParams.class);
            assertThatThrownBy(() -> register(rt, map("name", "pod-ok", "host", "http://x/y")))
                .isInstanceOf(InvalidParams.class);
            // full mode: the endpoint is unavailable as a whole
            assertThatThrownBy(() -> full.rmFacade.registerPods(SCOPE, List.of(entry("pod-a"))))
                .isInstanceOf(InvalidParams.class);
            // routing mode but the scope never went through config_sync
            assertThatThrownBy(() -> rt.rmFacade.registerPods("scope-unknown", List.of(entry("pod-a"))))
                .isInstanceOf(InvalidParams.class);
        }
    }

    // ---------------------------------------------------------------- allocation / empty pool

    @Test
    void route_declaredCapacityBeyondDerivedMax_placesAllSessions() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: three pods declared, derived max_pods=2 (sc=10/pc=5)
            rt.seedTemplate(map("scope_concurrency", 10, "pod_concurrency", 5));
            register(rt, entry("pod-0"), entry("pod-1"), entry("pod-2"));
            // When / Then: all ten sessions placed, sentinel bypasses the step-7 check
            for (int i = 0; i < 10; i++) {
                Map<String, Object> r = rt.route("sess_" + i);
                assertThat((String) r.get("pod_id")).startsWith("pod-");
                assertThat((String) r.get("pod_sse_url")).startsWith("http://pod-");
            }
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isEqualTo(10);
            for (String pod : rt.smState.scopePodIds(SCOPE)) {
                assertThat(rt.redis.opsForSet().size(rt.smState.k().podSessions(SCOPE, pod))).isLessThanOrEqualTo(5L);
            }
            assertThat(rt.k8s.deployedSpecs).isEmpty();
        }
    }

    @Test
    void route_poolExhausted_failsFastWithoutDeploy() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: one external pod, pc=1
            rt.seedTemplate(map("scope_concurrency", 5, "pod_concurrency", 1));
            register(rt, entry("pod-a"));
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo("pod-a");
            // When / Then: external supply wording, never a deploy, no deploying placeholder left
            assertThatThrownBy(() -> rt.route("sess_2")).isInstanceOf(NoPodAvailable.class)
                .hasMessageContaining("外部供给池");
            assertThat(rt.k8s.deployedSpecs).isEmpty();
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
        }
    }

    @Test
    void route_concurrentOnSingleIdlePod_allReuseIt() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: the pod is idle in RM and SM candidates are empty
            rt.seedTemplate(map("scope_concurrency", 20, "pod_concurrency", 20));
            register(rt, entry("pod-a"));
            assertThat(rt.rmState.idlePods(SCOPE)).containsExactly("pod-a");
            assertThat(rt.smState.scopePodIds(SCOPE)).isEmpty();
            // When
            List<Map<String, Object>> results = concurrentRoutes(rt, 8);
            // Then: winner reuses, losers reuse the registered pod; no exhaustion, no deploy
            Set<Object> pods = results.stream().map(r -> r.get("pod_id")).collect(Collectors.toSet());
            assertThat(pods).containsExactly("pod-a");
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isEqualTo(8);
            assertThat(rt.k8s.deployedSpecs).isEmpty();
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
        }
    }

    @Test
    void route_concurrentAfterReturnToIdle_reusesRegisteredPod() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: sessions cleared and the pod back in idle
            rt.seedTemplate(map("scope_concurrency", 20, "pod_concurrency", 20));
            register(rt, entry("pod-a"));
            rt.route("warm");
            rt.smState.evict("warm");
            assertThat(rt.smState.sweepIdleNotify(SCOPE, "pod-a")).isTrue();
            rt.rmOrchestrator.idleConsider("pod-a", SCOPE);
            assertThat(rt.rmState.idlePods(SCOPE)).containsExactly("pod-a");
            assertThat(rt.smState.scopePodIds(SCOPE)).doesNotContain("pod-a");
            // When
            List<Map<String, Object>> results = concurrentRoutes(rt, 6);
            // Then
            Set<Object> pods = results.stream().map(r -> r.get("pod_id")).collect(Collectors.toSet());
            assertThat(pods).containsExactly("pod-a");
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isEqualTo(6);
            assertThat(rt.k8s.deployedSpecs).isEmpty();
        }
    }

    /**
     * Truly parallel callers on a single idle external pod (no Python counterpart; documents the design
     * limitation shared with Python). Every route whose ROUTE_PLACE runs before the winner's SM register_pod
     * sees no candidate and calls RM acquire; LUA_ACQUIRE pops the idle pod for exactly one of them, the others
     * get max_reached / routing exhaustion and fail with NO_POD_AVAILABLE (retryable) - resource_manager/
     * orchestrator.py and session_manager/orchestrator.py behave the same on real Redis, where every command
     * suspends the coroutine. The outcomes vary from run to run; the invariants do not: at least the winner is
     * placed, every loser fails retryably, nothing is deployed or oversold, and the losers succeed on retry.
     */
    @Test
    void route_trulyParallelOnSingleIdlePod_losersFailRetryably() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: the pod is idle in RM and SM candidates are empty
            rt.seedTemplate(map("scope_concurrency", 20, "pod_concurrency", 20));
            register(rt, entry("pod-a"));
            int count = 8;
            Map<String, Object> outcomes = new ConcurrentHashMap<>();
            CountDownLatch start = new CountDownLatch(1);
            ThreadPoolExecutor pool = new ThreadPoolExecutor(count, count, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(count), r -> new Thread(r, "routing-parallel-route"));
            try {
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    String sid = "sess_" + i;
                    futures.add(CompletableFuture.runAsync(() -> {
                        awaitQuietly(start);
                        try {
                            outcomes.put(sid, rt.route(sid).get("pod_id"));
                        } catch (NoPodAvailable exc) {
                            outcomes.put(sid, exc);
                        }
                    }, pool));
                }
                // When the routes start together
                start.countDown();
                futures.forEach(CompletableFuture::join);
            } finally {
                pool.shutdownNow();
            }
            // Then: placed routes all share pod-a; losers carry the retryable routing-exhaustion 503
            List<String> placed = outcomes.entrySet().stream().filter(e -> "pod-a".equals(e.getValue()))
                .map(Map.Entry::getKey).toList();
            List<NoPodAvailable> losers = outcomes.values().stream().filter(NoPodAvailable.class::isInstance)
                .map(NoPodAvailable.class::cast).toList();
            assertThat(outcomes).hasSize(count);
            assertThat(placed.size() + losers.size()).isEqualTo(count);
            assertThat(placed).isNotEmpty();
            assertThat(losers).allSatisfy(exc -> {
                assertThat(exc.retryAfter()).isPositive();
                assertThat(exc.getMessage()).contains("routing");
            });
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isEqualTo(placed.size());
            assertThat(rt.smState.scopePodIds(SCOPE)).containsExactly("pod-a");
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
            assertThat(rt.k8s.deployedSpecs).isEmpty();
            // and every loser is placed on pod-a when it retries (the candidate is registered now)
            for (String sid : outcomes.keySet()) {
                if (!placed.contains(sid)) {
                    assertThat(rt.route(sid).get("pod_id")).isEqualTo("pod-a");
                }
            }
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isEqualTo(count);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted at the start barrier", exc);
        }
    }

    private static void fillCandidate(SmRuntimeFixture rt) {
        // Fully loaded candidate: ROUTE_PLACE -> need_acquire
        rt.smState.registerPod(SCOPE, "pod-a", "http://pod-a.as-svc:8080/sse", "v1");
        rt.redis.opsForSet().add(rt.smState.k().podSessions(SCOPE, "pod-a"), "stub_a");
        rt.redis.opsForSet().add(rt.smState.k().scopeSessions(SCOPE), "stub_a");
    }

    @Test
    void route_secondAcquireReturnsDifferentPod_isAllowed() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: candidates full; RM hands back pod-a, then pod-b
            rt.seedTemplate(map("scope_concurrency", 10, "pod_concurrency", 1));
            fillCandidate(rt);
            Iterator<Map<String, String>> seq = List.of(
                Map.of("pod_id", "pod-a", "pod_sse_url", "http://pod-a.as-svc:8080/sse"),
                Map.of("pod_id", "pod-b", "pod_sse_url", "http://pod-b.as-svc:8080/sse")).iterator();
            ResourceManagerFacade rm = spy(rt.rmFacade);
            doAnswer(inv -> seq.next()).when(rm).acquire(anyString(), any(), any(), any());
            SessionOrchestrator orchestrator = rt.newOrchestrator(rt.smState, rm);
            // When
            Map<String, Object> r = orchestrator.route("req-sess_new", "sess_new", "grp", "bot", "user");
            // Then: tried_pods only blocks the same machine
            assertThat(r.get("pod_id")).isEqualTo("pod-b");
        }
    }

    @Test
    void route_secondAcquireReturnsSamePod_raisesExhausted() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: candidates full; RM always hands back pod-a
            rt.seedTemplate(map("scope_concurrency", 10, "pod_concurrency", 1));
            fillCandidate(rt);
            ResourceManagerFacade rm = spy(rt.rmFacade);
            doAnswer(inv -> Map.of("pod_id", "pod-a", "pod_sse_url", "http://pod-a.as-svc:8080/sse"))
                .when(rm).acquire(anyString(), any(), any(), any());
            SessionOrchestrator orchestrator = rt.newOrchestrator(rt.smState, rm);
            // When / Then
            assertThatThrownBy(() -> orchestrator.route("req-sess_new", "sess_new", "grp", "bot", "user"))
                .isInstanceOf(NoPodAvailable.class).hasMessageContaining("外部供给池");
        }
    }

    // ---------------------------------------------------------------- death / adoption

    @Test
    void watchOnce_probeDeath_purgesWithoutDeleteThenAdopts() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given
            rt.seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 1));
            register(rt, entry("pod-a"), entry("pod-b"));
            String victim = (String) rt.route("sess_1").get("pod_id");
            String host = victim + ".as-svc.agentserver.svc";
            rt.k8s.unhealthyPods.add(host);
            // When: two consecutive probe failures
            rt.rmSweeper.watchOnce();
            assertThat(rt.rmState.allPodIds()).contains(victim);
            rt.rmSweeper.watchOnce();
            // Then: deregistered without physical delete, session evicted
            assertThat(rt.rmState.allPodIds()).doesNotContain(victim);
            assertThat(rt.k8s.deleted).isEmpty();
            assertThat(rt.smState.touch("sess_1", nowTs(), 60).touched()).isFalse();
            // StatefulSet recreates the same name: healthy again -> adopted -> allocated again
            rt.k8s.unhealthyPods.remove(host);
            int[] adopted = rt.rmOrchestrator.adoptDeclared(SCOPE);
            assertThat(adopted).containsExactly(1, 0);
            assertThat(rt.route("sess_2").get("pod_id")).isEqualTo(victim);
        }
    }

    @Test
    void adoptDeclared_pendingRegistration_isPickedUp() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: not ready at registration time
            rt.seedTemplate(Map.of());
            String host = "pod-late.as-svc.agentserver.svc";
            rt.k8s.unhealthyPods.add(host);
            Map<String, Object> result = register(rt, entry("pod-late"));
            assertThat((List<?>) result.get("pending")).isNotEmpty();
            // When
            rt.k8s.unhealthyPods.remove(host);
            int[] adopted = rt.rmOrchestrator.adoptDeclared(SCOPE);
            // Then
            assertThat(adopted[0]).isEqualTo(1);
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo("pod-late");
        }
    }

    @Test
    void watchOnce_externalPod_skipsK8sPhaseCheck() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: an external pod that is not in the fake cluster
            rt.seedTemplate(Map.of());
            register(rt, entry("pod-a"));
            // When
            rt.rmSweeper.watchOnce();
            rt.rmSweeper.watchOnce();
            // Then: probe passes, still in the pool
            assertThat(rt.rmState.allPodIds()).contains("pod-a");
        }
    }

    // ---------------------------------------------------------------- deregistration / cleanup

    @Test
    void deregisterPods_boundPod_evictsSessionsAndNeverDeletes() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given
            rt.seedTemplate(Map.of());
            register(rt, entry("pod-a"), entry("pod-b"));
            String victim = (String) rt.route("sess_1").get("pod_id");
            String other = "pod-a".equals(victim) ? "pod-b" : "pod-a";
            // When
            Map<String, Object> result = rt.rmFacade.deregisterPods(SCOPE, List.of(victim));
            // Then
            assertThat(result).isEqualTo(map("deregistered", List.of(victim), "evicted_sessions", 1));
            assertThat(rt.rmState.podInfo(victim)).isEmpty();
            assertThat(rt.rmState.declaredNames(SCOPE)).containsExactly(other);
            assertThat(rt.k8s.deleted).isEmpty();
            assertThat(rt.smState.touch("sess_1", nowTs(), 60).touched()).isFalse();
            // Idempotent replay
            Map<String, Object> result2 = rt.rmFacade.deregisterPods(SCOPE, List.of(victim));
            assertThat(result2.get("evicted_sessions")).isEqualTo(0);
        }
    }

    @Test
    void cleanup_routingMode_isRejected() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // When / Then
            assertThatThrownBy(() -> rt.rmFacade.cleanup(null, null)).isInstanceOf(InvalidParams.class);
        }
    }

    // ---------------------------------------------------------------- version exemptions

    @Test
    void configRefresh_externalPods_notBlockedAndSurvive() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: the session ends and the pod turns idle
            rt.seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
            register(rt, entry("pod-a"));
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo("pod-a");
            rt.smState.evict("sess_1");
            rt.smSweeper.sweepOnce();
            SmRuntimeFixture.await(() -> rt.rmState.idlePods(SCOPE).contains("pod-a"), 2000);
            // When: no 409 from external pods
            rt.configStore.configRefresh(Map.of());
            // Then: the same external pod is still allocatable (generation exemption)
            assertThat(rt.route("sess_2").get("pod_id")).isEqualTo("pod-a");
        }
    }

    @Test
    void configSync_imageChange_keepsExternalInCandidates() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given
            rt.seedTemplate(Map.of());
            register(rt, entry("pod-a"));
            rt.route("sess_1");
            // When: class-A change (deploy_ver changes)
            rt.seedTemplate(map("agent_image", "agentserver:2.0"));
            // Then: exemption 5, the external pod stays a candidate and takes new sessions
            assertThat(rt.smState.scopePodIds(SCOPE)).contains("pod-a");
            assertThat(rt.route("sess_2").get("pod_id")).isEqualTo("pod-a");
        }
    }

    @Test
    void configSync_scopeDeleted_dropsDeclaredAndDrains() throws InterruptedException {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given
            rt.seedTemplate(map("session_ttl", 1, "pod_concurrency", 1));
            register(rt, entry("pod-a"));
            rt.route("sess_1");
            // When: an empty full push deletes the scope
            rt.configStore.configSync(map("containers", List.of(), "templates", List.of(), "scopes", List.of()));
            // Then: declarations dropped; after expiry and the drain window reclaim unbinds without delete
            assertThat(rt.rmState.declaredNames(SCOPE)).isEmpty();
            long past = nowTs() - 10;
            rt.redis.opsForHash().put(rt.smState.k().session("sess_1"), "expiry", String.valueOf(past));
            rt.redis.opsForZSet().add(rt.smState.k().sessionExpiry(), "sess_1", past);
            rt.smSweeper.sweepOnce();
            Thread.sleep(1200);
            rt.rmSweeper.reclaimOnce();
            assertThat(rt.rmState.allPodIds()).doesNotContain("pod-a");
            assertThat(rt.k8s.deleted).isEmpty();
        }
    }

    // ---------------------------------------------------------------- sentinel (state layer)

    @Test
    void routePlace_sentinel_bypassesMaxPodsGate() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given: two fully loaded candidates (pc=1) and scope headroom (sc=10)
            SessionState sm = rt.smState;
            long now = nowTs();
            for (String pod : new String[] {"pod-1", "pod-2"}) {
                sm.registerPod(SCOPE, pod, "http://" + pod + ":8080/sse", "v1");
                rt.redis.opsForSet().add(sm.k().podSessions(SCOPE, pod), "stub_" + pod);
            }
            rt.redis.opsForSet().add(sm.k().scopeSessions(SCOPE), "stub_1", "stub_2");
            // When / Then: template value -> scope_full; sentinel -> need_acquire
            assertThat(sm.routePlace("sess_new", SCOPE, now + 60, 60, 10, 1, 1, now).action())
                .isEqualTo("scope_full");
            assertThat(sm.routePlace("sess_new", SCOPE, now + 60, 60, 10, 1,
                Orchestrator.ROUTING_MAX_PODS_SENTINEL, now).action()).isEqualTo("need_acquire");
        }
    }

    // ---------------------------------------------------------------- no-Lua mode

    @Test
    void route_noLuaMode_coreFlowEquivalent() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.of(false, "routing")) {
            // Given
            rt.seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
            Map<String, Object> result = register(rt, entry("pod-a"));
            assertThat(listOf(result.get("registered"))).extracting(r -> r.get("pod")).containsExactly("pod-a");
            // When / Then: pc=2 on the same pod
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo("pod-a");
            assertThat(rt.route("sess_2").get("pod_id")).isEqualTo("pod-a");
            // Sessions released -> idle -> re-allocated (no-Lua reuse branch exemption)
            rt.smState.evict("sess_1");
            rt.smState.evict("sess_2");
            rt.smSweeper.sweepOnce();
            SmRuntimeFixture.await(() -> rt.rmState.idlePods(SCOPE).contains("pod-a"), 2000);
            assertThat(rt.rmState.idlePods(SCOPE)).containsExactly("pod-a");
            assertThat(rt.route("sess_4").get("pod_id")).isEqualTo("pod-a");
        }
    }
}
