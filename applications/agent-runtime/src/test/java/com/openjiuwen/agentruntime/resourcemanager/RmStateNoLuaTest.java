/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Port of tests/resource_manager/test_rm_state_no_lua.py: dual-mode (Lua / no-Lua) equivalence suite of the
 * RM state layer.
 *
 * <p>Every invariant runs twice ({@code use_lua} true and false):
 * <ul>
 * <li>acquire: no_config / need_deploy placeholder against over-allocation / warm Pod reuse (deploy_ver +
 * generation match) / max_reached gate (placeholders included) / drain surge;</li>
 * <li>placeholder: autoscale placeholder (same gate, never touches the idle pool);</li>
 * <li>register: server-side generation stamp + placeholder cleared + hot standby enters idle;</li>
 * <li>release: idempotent without refreshing the timer / ghost guard (no revival after PURGE);</li>
 * <li>pop_idle / purge idempotent; deploy_follower_gate never over-admits;</li>
 * <li>reconcile self-healing: idle members without a timer get SET NX (backstop of the no-Lua crash
 * window).</li>
 * </ul>
 *
 * @since 2026-12-18
 */
class RmStateNoLuaTest {
    private static final long NOW = 1_000_000L;

    private static RmRedisFixture fixture;

    @BeforeAll
    static void startServer() {
        fixture = RmRedisFixture.start();
    }

    @AfterAll
    static void stopServer() {
        fixture.close();
    }

    @BeforeEach
    void flush() {
        fixture.flushAll();
    }

    private static void seedScope(ResourceState rm, Map<String, Object> cfg) {
        Map<String, Object> base = new HashMap<>();
        base.put("max_pods", 3);
        base.put("pod_ttl", 300);
        base.put("min_idle_pods", 0);
        base.putAll(cfg);
        rm.saveScopeConfig("sc", base);
    }

    private static void seedScope(ResourceState rm) {
        seedScope(rm, Map.of());
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void acquire_gatePlaceholderAndReuse_sameInBothModes(boolean useLua) {
        // Given
        ResourceState rm = fixture.state(useLua);
        seedScope(rm);
        // no_config
        assertThat(rm.acquire("nope", "v1", "t0").get(0)).isEqualTo("no_config");
        // need_deploy + placeholders count towards the gate (max_pods=3 -> the 4th is max_reached)
        assertThat(rm.acquire("sc", "v1", "t1").get(0)).isEqualTo("need_deploy");
        assertThat(rm.acquire("sc", "v1", "t2").get(0)).isEqualTo("need_deploy");
        assertThat(rm.acquire("sc", "v1", "t3").get(0)).isEqualTo("need_deploy");
        assertThat(rm.acquire("sc", "v1", "t4").get(0)).isEqualTo("max_reached");
        assertThat(rm.deployingCount("sc")).isEqualTo(3);
        // register clears the placeholder (t1) -> pods=1 + deploying={t2,t3} = 3, still full
        rm.registerPod("p1", "sc", "http://p1", "ip", "ns", "v1", "t1", false, NOW, 1, "/h", false);
        assertThat(rm.deployingCount("sc")).isEqualTo(2);
        assertThat(rm.acquire("sc", "v1", "t5").get(0)).isEqualTo("max_reached");
        rm.clearDeployToken("sc", "t2");
        assertThat(rm.acquire("sc", "v1", "t5").get(0)).isEqualTo("need_deploy");
        rm.clearDeployToken("sc", "t3");
        rm.clearDeployToken("sc", "t5");
        // reuse: version + generation both match
        rm.release("p1", "sc", NOW);
        assertThat(rm.acquire("sc", "v1", "t6")).containsExactly("reuse", "p1", "http://p1");
        assertThat(rm.idlePods("sc")).isEmpty();
        assertThat(rm.idleSince("p1")).isZero();
        // version mismatch: no reuse
        rm.release("p1", "sc", NOW);
        assertThat(rm.acquire("sc", "v9", "t7").get(0)).isEqualTo("need_deploy");
        rm.clearDeployToken("sc", "t7");
        // generation mismatch: no reuse
        rm.bumpGeneration("sc");
        assertThat(rm.acquire("sc", "v1", "t8").get(0)).isEqualTo("need_deploy");
        rm.clearDeployToken("sc", "t8");
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void acquire_drainEpoch_surgeAllowsOneMore(boolean useLua) {
        // Given
        ResourceState rm = fixture.state(useLua);
        seedScope(rm, Map.of("max_pods", 1));
        assertThat(rm.acquire("sc", "v1", "t1").get(0)).isEqualTo("need_deploy");
        assertThat(rm.acquire("sc", "v1", "t2").get(0)).isEqualTo("max_reached");
        // When a drain epoch is active -> cap+1
        rm.setDrainUntil("sc", NOW + 600, 700);
        // Then
        assertThat(rm.acquire("sc", "v1", "t3").get(0)).isEqualTo("need_deploy");
        rm.clearDrainUntil("sc");
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void deployPlaceholder_sameGate_neverTouchesIdlePool(boolean useLua) {
        // Given
        ResourceState rm = fixture.state(useLua);
        seedScope(rm, Map.of("max_pods", 2));
        rm.registerPod("p1", "sc", "http://p1", "ip", "ns", "v1", "none", true, NOW, 1, "/h", false);
        assertThat(rm.idlePods("sc")).containsExactly("p1");
        // When / Then placeholders count towards the gate (pods=1, max=2 -> full after one)
        assertThat(rm.deployPlaceholder("sc", "ph1")).isEqualTo("need_deploy");
        assertThat(rm.deployPlaceholder("sc", "ph2")).isEqualTo("max_reached");
        // the idle pool is untouched (hot standbys are not consumed by refills)
        assertThat(rm.idlePods("sc")).containsExactly("p1");
        assertThat(rm.idleSince("p1")).isEqualTo(NOW);
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void registerPod_generationBrandingAndIdle_sameInBothModes(boolean useLua) {
        // Given gen=2
        ResourceState rm = fixture.state(useLua);
        seedScope(rm);
        rm.bumpGeneration("sc");
        rm.bumpGeneration("sc");
        // When
        rm.registerPod("p1", "sc", "http://p1", "ip", "ns", "v1", "tok", true, NOW, 8086, "/hp", false);
        // Then the registration-time generation is stamped
        Map<String, String> info = rm.podInfo("p1");
        assertThat(info.get("generation")).isEqualTo("2");
        assertThat(info.get("phase")).isEqualTo("created");
        assertThat(info.get("sse_port")).isEqualTo("8086");
        assertThat(info.get("health_path")).isEqualTo("/hp");
        assertThat(info.get("created_ts")).isEqualTo(String.valueOf(NOW));
        assertThat(rm.idlePods("sc")).containsExactly("p1");
        assertThat(rm.idleSince("p1")).isEqualTo(NOW);
        // non-idle registration
        rm.registerPod("p2", "sc", "http://p2", "ip", "ns", "v1", "tok", false, NOW);
        assertThat(rm.idlePods("sc")).doesNotContain("p2");
        assertThat(rm.podCount("sc")).isEqualTo(2);
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void release_idempotentTimerAndGhostGuard_sameInBothModes(boolean useLua) {
        // Given
        ResourceState rm = fixture.state(useLua);
        seedScope(rm);
        rm.registerPod("p1", "sc", "http://p1", "ip", "ns", "v1", "t", false, NOW);
        // first transition to idle starts the timer
        assertThat(rm.release("p1", "sc", NOW)).isTrue();
        assertThat(rm.idleSince("p1")).isEqualTo(NOW);
        // a replay does not refresh the timer
        assertThat(rm.release("p1", "sc", NOW + 999)).isTrue();
        assertThat(rm.idleSince("p1")).isEqualTo(NOW);
        // no ghost revival after PURGE
        rm.purge("p1");
        assertThat(rm.release("p1", "sc", NOW)).isFalse();
        assertThat(rm.idlePods("sc")).isEmpty();
        // popped and back to idle = new idle period, timer restarts
        rm.registerPod("p1", "sc", "http://p1", "ip", "ns", "v1", "t", false, NOW);
        rm.release("p1", "sc", NOW);
        rm.popIdle("p1", "sc");
        rm.release("p1", "sc", NOW + 50);
        assertThat(rm.idleSince("p1")).isEqualTo(NOW + 50);
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void popIdleAndPurge_repeated_areIdempotent(boolean useLua) {
        // Given
        ResourceState rm = fixture.state(useLua);
        seedScope(rm);
        rm.registerPod("p1", "sc", "http://p1", "ip", "ns", "v1", "t", true, NOW);
        // When pop_idle twice (non-idle member: both no-ops)
        rm.popIdle("p1", "sc");
        rm.popIdle("p1", "sc");
        // Then
        assertThat(rm.idlePods("sc")).isEmpty();
        assertThat(rm.idleSince("p1")).isZero();
        // purge returns the scope and is idempotent
        assertThat(rm.purge("p1")).isEqualTo("sc");
        assertThat(rm.podInfo("p1")).isEmpty();
        assertThat(rm.podCount("sc")).isZero();
        assertThat(rm.allPodIds()).isEmpty();
        assertThat(rm.purge("p1")).isEmpty();
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void tryAddDeployFollower_capAndExpiredMembers_sameInBothModes(boolean useLua) {
        // Given
        ResourceState rm = fixture.state(useLua);
        seedScope(rm);
        String key = rm.k.scopeDeployFollowers("sc");
        // When / Then
        assertThat(rm.tryAddDeployFollower("sc", "f1", 2, NOW + 300, NOW)).isTrue();
        assertThat(rm.tryAddDeployFollower("sc", "f2", 2, NOW + 300, NOW)).isTrue();
        assertThat(rm.tryAddDeployFollower("sc", "f3", 2, NOW + 300, NOW)).isFalse();
        assertThat(rm.deployFollowerCount("sc")).isEqualTo(2);
        // when full, an expired member does not push out the seated ones (dead cleared first -> f4 still capped)
        rm.redis.opsForZSet().add(key, "dead", NOW - 1);
        assertThat(rm.tryAddDeployFollower("sc", "f4", 2, NOW + 300, NOW)).isFalse();
        // after a seat frees up the expired member is self-cleared and f4 gets in
        rm.removeDeployFollower("sc", "f2");
        rm.redis.opsForZSet().add(key, "dead", NOW - 1);
        assertThat(rm.tryAddDeployFollower("sc", "f4", 2, NOW + 300, NOW)).isTrue();
        Set<String> members = rm.redis.opsForZSet().range(key, 0, -1);
        assertThat(members).containsExactlyInAnyOrder("f1", "f4");
    }

    @Test
    void acquire_concurrentNoLua_neverOversells() throws Exception {
        // Given the no-Lua WATCH gate with max_pods=4 and 12 concurrent acquires
        ResourceState rm = fixture.state(false);
        seedScope(rm, Map.of("max_pods", 4));
        List<String> results = Collections.synchronizedList(new ArrayList<>());
        ThreadPoolExecutor pool = new ThreadPoolExecutor(12, 12, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(12), r -> new Thread(r, "rm-acquire-burst"));
        try {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String token = "tok" + i;
                futures.add(CompletableFuture.runAsync(
                    () -> results.add(rm.acquire("sc", "v1", token).get(0)), pool));
            }
            // When
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        // Then placeholders are exactly full, no over-allocation
        assertThat(results).hasSize(12);
        assertThat(results.stream().filter("need_deploy"::equals).count()).isEqualTo(4);
        assertThat(rm.deployingCount("sc")).isEqualTo(4);
    }

    @Test
    void reconcileOnce_idleMemberWithoutTimer_healsWithSetNx() {
        // Given the no-Lua crash window: SADD idle landed, SET idle_since lost
        ResourceState rm = fixture.state(false);
        seedScope(rm);
        rm.registerPod("p1", "sc", "http://p1", "ip", "ns", "v1", "t", true, NOW);
        rm.redis.delete(rm.k.podIdleSince("p1"));
        assertThat(rm.idleSince("p1")).isZero();
        // a K8s client that reports every Pod alive (bypasses orphan cleanup, focuses on the healing item)
        FakeK8sPodClient alive = new FakeK8sPodClient() {
            @Override
            public Optional<PodInfo> getPod(String podId, String namespace) {
                return Optional.of(new PodInfo(podId, namespace, "Running", true));
            }
        };
        ResourceSweeper sweeper = new ResourceSweeper(rm, alive, null);
        // When
        sweeper.reconcileOnce();
        // Then
        assertThat(rm.idleSince("p1")).isPositive();
        assertThat(rm.idlePods("sc")).containsExactly("p1");
        // an existing timer is not refreshed
        long t = rm.idleSince("p1");
        sweeper.reconcileOnce();
        assertThat(rm.idleSince("p1")).isEqualTo(t);
    }

    // ---------------------------------------------- routing supply mode (2026-10, both modes)

    /** Seeds the external shape: scope config + declared entry + external registration into idle. */
    private static void seedExternal(ResourceState rm, boolean declared) {
        seedScope(rm, Map.of("deploy_ver", "ver1"));
        if (declared) {
            rm.addDeclared("sc", Map.of("pod-x", "{\"host\": \"pod-x.svc\", \"declared_ts\": 1}"));
        }
        rm.registerPod("pod-x", "sc", "http://pod-x.svc:8080/sse", "pod-x.svc", "default",
            "ver1", "", true, NOW, 8080, "/health", true);
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void declared_crud_sameInBothModes(boolean useLua) {
        // Given
        ResourceState rm = fixture.state(useLua);
        // When / Then
        rm.addDeclared("sc", Map.of("pod-x", "{\"host\": \"h1\", \"declared_ts\": 1}",
            "pod-y", "{\"host\": \"h2\", \"declared_ts\": 1}"));
        assertThat(rm.declaredNames("sc")).containsExactly("pod-x", "pod-y");
        assertThat(rm.declaredEntries("sc").get("pod-x")).isEqualTo("{\"host\": \"h1\", \"declared_ts\": 1}");
        assertThat(rm.declaredScopeIds()).containsExactly("sc");
        assertThat(rm.removeDeclared("sc", List.of("pod-y"))).isEqualTo(1);
        assertThat(rm.declaredNames("sc")).containsExactly("pod-x");
        assertThat(rm.dropDeclared("sc")).isEqualTo(1);
        assertThat(rm.declaredNames("sc")).isEmpty();
        // idempotent: dropping an empty table returns 0; the scope enumeration converges to empty
        assertThat(rm.dropDeclared("sc")).isZero();
        assertThat(rm.declaredScopeIds()).isEmpty();
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void acquire_declaredMember_exemptFromVersionFilter(boolean useLua) {
        // Given an external declared Pod registered with ver1 and a lagging generation
        ResourceState rm = fixture.state(useLua);
        seedExternal(rm, true);
        rm.bumpGeneration("sc");
        // When
        List<String> ret = rm.acquire("sc", "ver2", "t1");
        // Then reused although version and generation do not match
        assertThat(ret.subList(0, 2)).containsExactly("reuse", "pod-x");
        assertThat(ret.get(2)).isEqualTo("http://pod-x.svc:8080/sse");
        // losing the declaration lifts the exemption: pod-z registered undeclared, pod-x undeclared and back
        // to idle -> neither is exempt
        rm.registerPod("pod-z", "sc", "http://h3:8080/sse", "h3", "default", "ver1", "", true, NOW, null, "",
            true);
        rm.removeDeclared("sc", List.of("pod-x"));
        rm.release("pod-x", "sc", NOW + 10);
        rm.bumpGeneration("sc");
        assertThat(rm.acquire("sc", "ver2", "t2").get(0)).isEqualTo("need_deploy");
        rm.clearDeployToken("sc", "t2");
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void registerPod_externalFlag_purgeKeepsDeclared(boolean useLua) {
        // Given
        ResourceState rm = fixture.state(useLua);
        seedExternal(rm, true);
        // When / Then external=1 lands in pod:info; PURGE clears the Pod accounting only
        assertThat(rm.podInfo("pod-x").get("external")).isEqualTo("1");
        assertThat(rm.purge("pod-x")).isEqualTo("sc");
        assertThat(rm.podInfo("pod-x")).isEmpty();
        assertThat(rm.declaredNames("sc")).containsExactly("pod-x");
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void hasLaggedPods_declaredMember_ignoredUntilDropped(boolean useLua) {
        // Given a declared Pod lagging in generation
        ResourceState rm = fixture.state(useLua);
        seedExternal(rm, true);
        rm.bumpGeneration("sc");
        // When / Then exempt while declared, lagging after drop
        assertThat(rm.hasLaggedPods("sc")).isFalse();
        rm.dropDeclared("sc");
        assertThat(rm.hasLaggedPods("sc")).isTrue();
    }
}
