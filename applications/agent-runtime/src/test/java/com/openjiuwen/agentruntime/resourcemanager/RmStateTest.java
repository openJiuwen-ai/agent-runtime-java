/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Port of tests/resource_manager/test_rm_state.py: RM state layer unit tests (M2) for LUA_ACQUIRE / REGISTER /
 * RELEASE / PURGE, scope enumeration and the follower waiting room.
 *
 * <p>Covers the Redis-side assertions of HLD scenario I (warm Pod reuse / deploy placeholder / cap / deploy_ver
 * filter), K (state before reclaim) and G/J (purge cleanup). The cluster dict-cursor shim of issue #4581 has no
 * Java counterpart (Spring's {@code scan} drives the cursor); its logic -- multi-page continuation -- is checked
 * against jedis-mock with more keys than one SCAN page.
 *
 * @since 2026-12-18
 */
class RmStateTest {
    /** scope_id is pushed by config_sync; the tests use a literal. */
    private static final String SCOPE = "grp-bot";

    private static final long NOW = 1_000_000L;

    private static RmRedisFixture fixture;

    private ResourceState rmState;

    @BeforeAll
    static void startServer() {
        fixture = RmRedisFixture.start();
    }

    @AfterAll
    static void stopServer() {
        fixture.close();
    }

    @BeforeEach
    void setUp() {
        fixture.flushAll();
        rmState = fixture.state(true);
    }

    private StringRedisTemplate redis() {
        return rmState.redis;
    }

    /** Seeds the scope pool: config (min_idle=1 / max_pods=2 / pod_ttl=300) + warm Pod pod_w. */
    private ResourceState scopePool() {
        rmState.saveScopeConfig(SCOPE, Map.of("min_idle_pods", 1, "max_pods", 2, "pod_ttl", 300,
            "deploy_ver", "ver1"));
        rmState.registerPod("pod_w", SCOPE, "http://10.0.0.1:8080/sse", "10.0.0.1", "default",
            "ver1", "token-warmup", true, NOW);
        return rmState;
    }

    private boolean isMember(String key, String member) {
        return Boolean.TRUE.equals(redis().opsForSet().isMember(key, member));
    }

    private boolean exists(String key) {
        return Boolean.TRUE.equals(redis().hasKey(key));
    }

    // ---------------------------------------------------------------- scenario I: acquire

    @Test
    void acquire_noConfig_returnsNoConfig() {
        // Given an empty Redis / When
        List<String> ret = rmState.acquire(SCOPE, "ver1", "t1");
        // Then
        assertThat(ret.get(0)).isEqualTo("no_config");
    }

    @Test
    void acquire_matchingWarmPod_reusesAndClearsTimer() {
        // Given a warm Pod of the matching version
        ResourceState pool = scopePool();
        // When
        List<String> ret = pool.acquire(SCOPE, "ver1", "t1");
        // Then reused (zero deploy), removed from idle and timer cleared
        assertThat(ret).containsExactly("reuse", "pod_w", "http://10.0.0.1:8080/sse");
        assertThat(isMember(pool.k.scopeIdle(SCOPE), "pod_w")).isFalse();
        assertThat(exists(pool.k.podIdleSince("pod_w"))).isFalse();
    }

    @Test
    void acquire_staleVersionWarmPod_skipsAndPlacesToken() {
        // Given a warm Pod of ver1 (scenario M)
        ResourceState pool = scopePool();
        // When a ver2 request arrives
        List<String> ret = pool.acquire(SCOPE, "ver2", "t1");
        // Then no matching warm Pod and below max_pods -> placeholder; the old warm Pod stays idle
        assertThat(ret.get(0)).isEqualTo("need_deploy");
        assertThat(isMember(pool.k.scopeIdle(SCOPE), "pod_w")).isTrue();
        pool.clearDeployToken(SCOPE, "t1");
        assertThat(pool.deployingCount(SCOPE)).isZero();
    }

    @Test
    void acquire_afterWarmPodTaken_needDeployTokenCountsTowardsCap() {
        // Given the warm Pod already taken
        ResourceState pool = scopePool();
        pool.acquire(SCOPE, "ver1", "t0");
        // When
        List<String> ret = pool.acquire(SCOPE, "ver1", "t1");
        // Then
        assertThat(ret.get(0)).isEqualTo("need_deploy");
        assertThat(pool.deployingCount(SCOPE)).isEqualTo(1);
        // the deploying placeholder counts towards the cap
        pool.saveScopeConfig(SCOPE, Map.of("max_pods", 1));
        assertThat(pool.acquire(SCOPE, "ver1", "t2").get(0)).isEqualTo("max_reached");
    }

    @Test
    void acquire_capReached_returnsMaxReached() {
        // Given max_pods=1 and one registered busy Pod
        rmState.saveScopeConfig(SCOPE, Map.of("max_pods", 1));
        rmState.registerPod("pod_1", SCOPE, "http://x/sse", "ip", "ns", "ver1", "tok", false, NOW);
        // When / Then
        assertThat(rmState.acquire(SCOPE, "ver1", "t1").get(0)).isEqualTo("max_reached");
    }

    // ---------------------------------------------------------------- REGISTER

    @Test
    void registerPod_inUse_registersWithoutIdle() {
        // Given
        ResourceState pool = scopePool();
        // When
        pool.registerPod("pod_2", SCOPE, "http://10.0.0.2:8080/sse", "10.0.0.2", "default",
            "ver1", "tok-1", false, NOW + 5);
        // Then
        assertThat(pool.podCount(SCOPE)).isEqualTo(2);
        assertThat(pool.deployingCount(SCOPE)).isZero();
        assertThat(isMember(pool.k.podsAll(), "pod_2")).isTrue();
        Map<String, String> info = pool.podInfo("pod_2");
        assertThat(info.get("scope_id")).isEqualTo(SCOPE);
        assertThat(info.get("pod_ip")).isEqualTo("10.0.0.2");
        assertThat(info.get("deploy_ver")).isEqualTo("ver1");
        // not a hot standby: not in the idle pool and no idle_since timer
        assertThat(exists(pool.k.podIdleSince("pod_2"))).isFalse();
        assertThat(pool.idlePods(SCOPE)).doesNotContain("pod_2");
    }

    @Test
    void registerPod_idleFlag_entersIdlePoolWithTimer() {
        // Given
        ResourceState pool = scopePool();
        // When a hot standby registers (autoscale scenario H)
        pool.registerPod("pod_hot", SCOPE, "http://10.0.0.3:8080/sse", "10.0.0.3", "default",
            "ver1", "tok-2", true, NOW + 10);
        // Then idle pool + idle_since (invariant 5)
        assertThat(isMember(pool.k.scopeIdle(SCOPE), "pod_hot")).isTrue();
        assertThat(pool.idleSince("pod_hot")).isEqualTo(NOW + 10);
    }

    // ---------------------------------------------------------------- RELEASE (scenario D/K entry)

    @Test
    void release_busyPod_transitionsToIdleWithNewTimer() {
        // Given a busy Pod (popped out of idle by acquire)
        ResourceState pool = scopePool();
        redis().opsForSet().remove(pool.k.scopeIdle(SCOPE), "pod_w");
        // When
        boolean ok = pool.release("pod_w", SCOPE, NOW + 30);
        // Then
        assertThat(ok).isTrue();
        assertThat(pool.idleSince("pod_w")).isEqualTo(NOW + 30);
    }

    @Test
    void release_repeated_isIdempotent() {
        // Given
        ResourceState pool = scopePool();
        // When repeated / late releases arrive
        pool.release("pod_w", SCOPE, NOW + 30);
        pool.release("pod_w", SCOPE, NOW + 40);
        // Then no side effect
        assertThat(redis().opsForSet().size(pool.k.scopeIdle(SCOPE))).isEqualTo(1L);
    }

    @Test
    void release_replay_doesNotRefreshIdleSince() {
        // Given pod_w registered straight into idle (idle_since=NOW); every later release is a replay
        ResourceState pool = scopePool();
        // When periodic replays arrive
        for (long later : new long[] {NOW + 30, NOW + 60, NOW + 90}) {
            pool.release("pod_w", SCOPE, later);
        }
        // Then the timer keeps the first transition time
        assertThat(pool.idleSince("pod_w")).isEqualTo(NOW);
        // popped by acquire (SREM) and back to idle = new idle period, timer restarts
        redis().opsForSet().remove(pool.k.scopeIdle(SCOPE), "pod_w");
        pool.release("pod_w", SCOPE, NOW + 120);
        assertThat(pool.idleSince("pod_w")).isEqualTo(NOW + 120);
    }

    @Test
    void release_onPurgedPod_isNoop() {
        // Given
        ResourceState pool = scopePool();
        assertThat(pool.release("pod_w", SCOPE, NOW + 30)).isTrue();
        pool.purge("pod_w");
        // When a late replay arrives
        boolean ok = pool.release("pod_w", SCOPE, NOW + 60);
        // Then not revived as an idle ghost member and the timer key is not rebuilt
        assertThat(ok).isFalse();
        assertThat(isMember(pool.k.scopeIdle(SCOPE), "pod_w")).isFalse();
        assertThat(pool.idleSince("pod_w")).isZero();
    }

    // ---------------------------------------------------------------- PURGE (scenario G/J/K cleanup)

    @Test
    void purge_registeredPod_clearsAllRmState() {
        // Given
        ResourceState pool = scopePool();
        // When
        String scope = pool.purge("pod_w");
        // Then
        assertThat(scope).isEqualTo(SCOPE);
        assertThat(exists(pool.k.podInfo("pod_w"))).isFalse();
        assertThat(exists(pool.k.podIdleSince("pod_w"))).isFalse();
        assertThat(isMember(pool.k.podsAll(), "pod_w")).isFalse();
        assertThat(pool.podCount(SCOPE)).isZero();
        assertThat(redis().opsForSet().size(pool.k.scopeIdle(SCOPE))).isZero();
    }

    @Test
    void purge_unknownPod_returnsEmpty() {
        // Given / When / Then idempotent
        assertThat(rmState.purge("ghost")).isEmpty();
    }

    // ---------------------------------------------------------------- scope enumeration

    @Test
    void knownScopeIds_savedConfigs_listedSorted() {
        // Given
        rmState.saveScopeConfig("scopeA", Map.of("max_pods", 1));
        rmState.saveScopeConfig("scopeB", Map.of("max_pods", 2));
        // When / Then
        assertThat(rmState.knownScopeIds()).containsExactly("scopeA", "scopeB");
    }

    @Test
    void scanScopeIds_morePagesThanOneScan_continuesCursorToTheEnd() {
        // Given more config keys than one SCAN page (REINDEX_SCAN_COUNT) plus non-matching keys
        // (regression anchor of issue #4581: the continuation must follow the cursor until it returns 0)
        int total = State.REINDEX_SCAN_COUNT + 500;
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            String scopeId = String.format("s%05d", i);
            expected.add(scopeId);
        }
        redis().executePipelined((RedisCallback<Object>) connection -> {
            for (String scopeId : expected) {
                connection.hashCommands().hSet(
                    rmState.k.scopeConfig(scopeId).getBytes(UTF_8),
                    "max_pods".getBytes(UTF_8),
                    "1".getBytes(UTF_8));
            }
            return null;
        });
        redis().opsForValue().set(rmState.k.podIdleSince("not-a-scope"), "x");
        redis().opsForHash().put(rmState.k.scopeDeclared("declared-only"), "p0", "{}");
        // When
        List<String> ids = rmState.scanScopeIds();
        // Then
        assertThat(ids).hasSize(total).containsExactlyElementsOf(expected);
    }

    @Test
    void knownScopeIds_readsIndexWithoutScanning() {
        // Given configs saved through save_scope_config (registers the index) and a client that records SCAN
        StringRedisTemplate spied = spy(redis());
        ResourceState state = new ResourceState(spied, new RMKeys(RmRedisFixture.PREFIX), true);
        state.saveScopeConfig("s-a", Map.of("min_idle_pods", 1));
        state.saveScopeConfig("s-b", Map.of("min_idle_pods", 0));
        // When
        List<String> ids = state.knownScopeIds();
        // Then the steady-state enumeration never scans the keyspace
        assertThat(ids).containsExactly("s-a", "s-b");
        verify(spied, never()).scan(any());
        // a generation bump registers the scope too (refresh bumps first; HINCRBY creates the config hash)
        state.bumpGeneration("s-c");
        assertThat(state.knownScopeIds()).containsExactly("s-a", "s-b", "s-c");
    }

    @Test
    void reindexScopes_legacyKeys_seedsIndexOnceThenSkips() {
        // Given legacy keys written directly (before the index existed)
        redis().opsForHash().put(rmState.k.scopeConfig("legacy-1"), "max_pods", "2");
        redis().opsForHash().put(rmState.k.scopeConfig("legacy-2"), "max_pods", "2");
        redis().opsForHash().put(rmState.k.scopeDeclared("legacy-2"), "p0", "{}");
        assertThat(rmState.knownScopeIds()).isEmpty();
        // When
        int seeded = rmState.reindexScopes();
        // Then
        assertThat(seeded).isEqualTo(2);
        assertThat(rmState.knownScopeIds()).containsExactly("legacy-1", "legacy-2");
        assertThat(rmState.declaredScopeIds()).containsExactly("legacy-2");
        // completion marker -> the second run is skipped (-1): one full scan per Redis
        assertThat(rmState.reindexScopes()).isEqualTo(-1);
        // force rescans unconditionally (operator repair of drift)
        redis().opsForSet().remove(rmState.k.scopesIndex(), "legacy-1");
        assertThat(rmState.reindexScopes(true)).isEqualTo(2);
        assertThat(rmState.knownScopeIds()).containsExactly("legacy-1", "legacy-2");
    }

    @Test
    void forgetScope_retiredScope_dropsConfigAndIndex() {
        // Given
        rmState.saveScopeConfig("s-dead", Map.of("min_idle_pods", 0, "retired", 1));
        rmState.setDrainUntil("s-dead", NOW + 60, 120);
        assertThat(rmState.knownScopeIds()).containsExactly("s-dead");
        // When
        rmState.forgetScope("s-dead");
        // Then
        assertThat(rmState.knownScopeIds()).isEmpty();
        assertThat(rmState.loadScopeConfig("s-dead")).isEmpty();
        assertThat(rmState.drainUntil("s-dead")).isEmpty();
    }

    @Test
    void declaredIndex_addRemoveDrop_tracksMembership() {
        // Given / When / Then
        rmState.addDeclared("s-ext", Map.of("p0", "{}", "p1", "{}"));
        assertThat(rmState.declaredScopeIds()).containsExactly("s-ext");
        // half removed: still indexed
        assertThat(rmState.removeDeclared("s-ext", List.of("p0"))).isEqualTo(1);
        assertThat(rmState.declaredScopeIds()).containsExactly("s-ext");
        // removed to empty: leaves the index
        assertThat(rmState.removeDeclared("s-ext", List.of("p1"))).isEqualTo(1);
        assertThat(rmState.declaredScopeIds()).isEmpty();
        // drop leaves the index idempotently
        rmState.addDeclared("s-ext", Map.of("p0", "{}"));
        assertThat(rmState.dropDeclared("s-ext")).isEqualTo(1);
        assertThat(rmState.declaredScopeIds()).isEmpty();
    }

    // ---------------------------------------------------------------- follower waiting room

    @Test
    void tryAddDeployFollower_overCap_selfWithdraws() {
        // Given / When / Then: the max+1-th follower withdraws itself (ZADD first + ZCARD check, atomic)
        assertThat(rmState.tryAddDeployFollower(SCOPE, "f1", 1, NOW + 60, NOW)).isTrue();
        assertThat(rmState.tryAddDeployFollower(SCOPE, "f2", 1, NOW + 60, NOW)).isFalse();
        assertThat(rmState.deployFollowerCount(SCOPE)).isEqualTo(1);
    }

    @Test
    void tryAddDeployFollower_concurrentBurst_respectsCap() throws Exception {
        // Given a burst of 6 simultaneous admissions with cap 2
        ThreadPoolExecutor pool = new ThreadPoolExecutor(6, 6, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(6), r -> new Thread(r, "rm-follower-burst"));
        AtomicInteger admitted = new AtomicInteger();
        try {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                String follower = "f-" + i;
                futures.add(CompletableFuture.runAsync(() -> {
                    if (rmState.tryAddDeployFollower(SCOPE, follower, 2, NOW + 60, NOW)) {
                        admitted.incrementAndGet();
                    }
                }, pool));
            }
            // When
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        // Then
        assertThat(admitted.get()).isEqualTo(2);
        assertThat(rmState.deployFollowerCount(SCOPE)).isEqualTo(2);
    }

    @Test
    void tryAddDeployFollower_expiredMember_purgedBeforeAdmission() {
        // Given a member whose deadline passed (crashed waiting process)
        assertThat(rmState.tryAddDeployFollower(SCOPE, "f-dead", 1, NOW + 10, NOW)).isTrue();
        // When time moves past f-dead's deadline
        boolean admitted = rmState.tryAddDeployFollower(SCOPE, "f-new", 1, NOW + 100, NOW + 11);
        // Then the expired member no longer takes the slot
        assertThat(admitted).isTrue();
        assertThat(rmState.deployFollowerCount(SCOPE)).isEqualTo(1);
    }

    @Test
    void removeDeployFollower_member_removedIdempotently() {
        // Given
        assertThat(rmState.tryAddDeployFollower(SCOPE, "f1", 1, NOW + 60, NOW)).isTrue();
        // When
        rmState.removeDeployFollower(SCOPE, "f1");
        // Then
        assertThat(rmState.deployFollowerCount(SCOPE)).isZero();
        rmState.removeDeployFollower(SCOPE, "f1");
        assertThat(rmState.deployFollowerCount(SCOPE)).isZero();
    }

    @Test
    void lockHeld_beforeAndAfterSet_reflectsKey() {
        // Given
        String key = rmState.k.lockDeploy(SCOPE);
        assertThat(rmState.lockHeld(key)).isFalse();
        // When
        redis().opsForValue().set(key, "leader", Duration.ofSeconds(30));
        // Then
        assertThat(rmState.lockHeld(key)).isTrue();
    }

    @Test
    void podIds_scopePool_listsScopePods() {
        // Given / When / Then
        assertThat(scopePool().podIds(SCOPE)).containsExactly("pod_w");
    }
}
