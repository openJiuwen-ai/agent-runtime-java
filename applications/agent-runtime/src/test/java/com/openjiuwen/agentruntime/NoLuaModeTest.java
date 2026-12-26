/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static com.openjiuwen.agentruntime.IntegrationRuntime.SCOPE;
import static com.openjiuwen.agentruntime.IntegrationRuntime.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.openjiuwen.agentruntime.sessionmanager.SessionNoLua;

/**
 * Port of tests/integration/test_no_lua_mode.py.
 *
 * <p>No-Lua mode ({@code AGENT_RUNTIME_REDIS_LUA=off}) full component chain: same scenario surface as
 * test_route_flow but with the state facades on the WATCH/MULTI/EXEC path ({@code use_lua=False}) - route /
 * touch / rebind / scaling / sweeper / config_sync (including the SM lock unlock / refresh_lock on watch_cas)
 * must be equivalent without EVAL.
 *
 * @since 2026-12-18
 */
class NoLuaModeTest {
    private static final int ROUTES = 30;

    @Test
    void route_fullFlowNoLua_deployAffinityPackingScaleOut() {
        try (IntegrationRuntime rt = IntegrationRuntime.noLua()) {
            // Given
            rt.seedTemplate(Map.of());
            // When / Then: first route deploys, registers and places
            Map<String, Object> r1 = rt.route("sess_1");
            assertThat((String) r1.get("pod_id")).startsWith("agentserver-");
            assertThat(rt.smState.scopePodIds(SCOPE)).containsExactly((String) r1.get("pod_id"));
            assertThat(rt.rmState.podCount(SCOPE)).isEqualTo(1);
            // affinity renewal (refresh branch)
            assertThat(rt.route("sess_1").get("pod_id")).isEqualTo(r1.get("pod_id"));
            // packing + scale out (pod_concurrency=2)
            Map<String, Object> r3 = rt.route("sess_2");
            Map<String, Object> r4 = rt.route("sess_3");
            assertThat(r3.get("pod_id")).isEqualTo(r1.get("pod_id"));
            assertThat(r4.get("pod_id")).isNotEqualTo(r1.get("pod_id"));
            assertThat(rt.smState.scopePodIds(SCOPE)).hasSize(2);
        }
    }

    @Test
    void route_scopeFullNoLua_fastFailScopeFull() {
        try (IntegrationRuntime rt = IntegrationRuntime.noLua()) {
            // Given all pods full and max_pods reached (cc=4/pc=2)
            rt.seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
            for (String sid : List.of("sess_1", "sess_2", "sess_3", "sess_4")) {
                rt.route(sid);
            }
            // When / Then: immediate 503 ScopeFull
            assertThatThrownBy(() -> rt.route("sess_5")).isInstanceOf(ScopeFull.class);
        }
    }

    @Test
    void touchAndSweeper_noLua_expiryEvictionThenIdle() {
        try (IntegrationRuntime rt = IntegrationRuntime.noLua()) {
            // Given
            rt.seedTemplate(Map.of());
            Map<String, Object> r1 = rt.route("sess_1");
            assertThat(rt.smState.touch("sess_1", Util.nowTs() + 1).touched()).isTrue();
            // When the expiry is moved to the past (only the TTL values, never the clock) and the sweeper runs
            long past = Util.nowTs() - 10;
            rt.redis.opsForHash().put(rt.smState.k().session("sess_1"), "expiry", String.valueOf(past));
            rt.redis.opsForZSet().add(rt.smState.k().sessionExpiry(), "sess_1", past);
            rt.smSweeper.sweepOnce();
            // Then
            assertThat(rt.smState.sessionHash("sess_1")).isEmpty();
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isZero();
            // empty pod pass: candidate removed + idle_consider to the warm pool (fire-and-forget)
            String pod = (String) r1.get("pod_id");
            rt.smSweeper.sweepOnce();
            assertThat(IntegrationRuntime.await(() -> rt.rmState.idlePods(SCOPE).contains(pod), 2000)).isTrue();
            assertThat(rt.smState.scopePodIds(SCOPE)).doesNotContain(pod);
            assertThat(rt.rmState.idleSince(pod)).isPositive();
        }
    }

    /**
     * Port of test_concurrent_route_no_oversell_no_lua with the Python assertions unchanged.
     *
     * <p>Python gathers 30 coroutines on ONE event loop over fakeredis; fakeredis replies without suspending
     * the coroutine and FakeK8sPodClient.deploy never awaits, so each route runs to completion before the next
     * one starts. One worker thread reproduces exactly that schedule, so the test is deterministic and keeps
     * the strict Python outcome set (only ok or ScopeFull). Truly parallel callers are covered by
     * {@link #route_trulyParallelNoLua_neverOversellsAndConverges()}.
     */
    @Test
    void route_concurrentNoLua_noOversell() {
        try (IntegrationRuntime rt = IntegrationRuntime.noLua()) {
            // Given cc=10/pc=5 (max_pods=2)
            rt.seedTemplate(map("scope_concurrency", 10, "pod_concurrency", 5));
            List<String> results = new CopyOnWriteArrayList<>();
            ThreadPoolExecutor loop = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(ROUTES), r -> new Thread(r, "no-lua-event-loop"));
            try {
                // When 30 routes are gathered
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (int i = 0; i < ROUTES; i++) {
                    String sid = "sess_" + i;
                    futures.add(CompletableFuture.runAsync(() -> results.add(routeOkOrFull(rt, sid)), loop));
                }
                futures.forEach(CompletableFuture::join);
            } finally {
                loop.shutdownNow();
            }
            // Then exactly the gate capacity is admitted and no pod is oversold
            assertThat(results).hasSize(ROUTES);
            assertThat(results.stream().filter("ok"::equals).count()).isEqualTo(10);
            assertNoOversell(rt);
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isEqualTo(10);
        }
    }

    /**
     * Truly parallel variant (no Python counterpart): 30 routes released together by a start barrier.
     *
     * <p>With parallel callers both ports (Python on real Redis, where every command suspends the coroutine)
     * can return outcomes the serial schedule never produces: NO_POD_AVAILABLE (503, retryable) when a route
     * loses the deploy lock and the follower room (pc-1) is full, the leader aborts, or max_pods counts an
     * in-flight placeholder; and an exhausted RM WATCH budget (5 attempts, no per-scope serialization in
     * resource_manager/no_lua.py), which surfaces as WatchError (framework {@code internal}). The invariants must
     * hold regardless: no gate is oversold at any time, no placeholder leaks, and retrying the non-final outcomes
     * one at a time (as a client would) converges to exactly the gate capacity.
     */
    @Test
    void route_trulyParallelNoLua_neverOversellsAndConverges() {
        try (IntegrationRuntime rt = IntegrationRuntime.noLua()) {
            // Given cc=10/pc=5 (max_pods=2)
            rt.seedTemplate(map("scope_concurrency", 10, "pod_concurrency", 5));
            Map<String, String> outcomes = new ConcurrentHashMap<>();
            CountDownLatch start = new CountDownLatch(1);
            ThreadPoolExecutor pool = new ThreadPoolExecutor(ROUTES, ROUTES, 10, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(ROUTES), r -> new Thread(r, "no-lua-parallel-route"));
            try {
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (int i = 0; i < ROUTES; i++) {
                    String sid = "sess_" + i;
                    futures.add(CompletableFuture.runAsync(() -> {
                        awaitQuietly(start);
                        outcomes.put(sid, routeOutcome(rt, sid));
                    }, pool));
                }
                // When the 30 routes start together
                start.countDown();
                futures.forEach(CompletableFuture::join);
            } finally {
                pool.shutdownNow();
            }
            // Then the gates hold right after the burst
            assertThat(outcomes).hasSize(ROUTES);
            assertThat(outcomes.values()).allMatch(o -> List.of("ok", "full", "no_pod", "watch_error").contains(o));
            assertNoOversell(rt);
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isEqualTo(count(outcomes, "ok"));
            assertThat(rt.rmState.deployingCount(SCOPE)).isZero();
            // and serial retries of the non-final outcomes converge to the gate capacity
            for (Map.Entry<String, String> e : outcomes.entrySet()) {
                if (!"ok".equals(e.getValue()) && !"full".equals(e.getValue())) {
                    e.setValue(routeOkOrFull(rt, e.getKey()));
                }
            }
            assertThat(count(outcomes, "ok")).isEqualTo(10);
            assertThat(count(outcomes, "full")).isEqualTo(ROUTES - 10);
            assertNoOversell(rt);
            assertThat(rt.smState.scopeSessionCount(SCOPE)).isEqualTo(10);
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

    private static long count(Map<String, String> outcomes, String outcome) {
        return outcomes.values().stream().filter(outcome::equals).count();
    }

    private static void assertNoOversell(IntegrationRuntime rt) {
        assertThat(rt.smState.scopeSessionCount(SCOPE)).isLessThanOrEqualTo(10);
        assertThat(rt.rmState.podCount(SCOPE)).isLessThanOrEqualTo(2);
        for (String pod : rt.smState.scopePodIds(SCOPE)) {
            assertThat(rt.redis.opsForSet().size(rt.smState.k().podSessions(SCOPE, pod))).isLessThanOrEqualTo(5);
        }
    }

    /** Python {@code one(i)}: ok or ScopeFull; any other outcome fails the test. */
    private static String routeOkOrFull(IntegrationRuntime rt, String sid) {
        try {
            rt.route(sid);
            return "ok";
        } catch (ScopeFull exc) {
            return "full";
        }
    }

    private static String routeOutcome(IntegrationRuntime rt, String sid) {
        try {
            return routeOkOrFull(rt, sid);
        } catch (NoPodAvailable exc) {
            return "no_pod";
        } catch (SessionNoLua.WatchError exc) {
            return "watch_error";
        }
    }

    @Test
    void configSyncLock_noLua_ownerOnlyUnlockAndRefresh() {
        try (IntegrationRuntime rt = IntegrationRuntime.noLua()) {
            // Given
            rt.seedTemplate(Map.of());
            rt.seedTemplate("tpl-2", SCOPE, Map.of());
            String key = rt.smState.k().lockConfigSync();
            assertThat(rt.smState.tryLock(key, 30, "tok-a")).isTrue();
            // When a non-owner unlocks -> nothing happens
            rt.smState.unlock(key, "tok-b");
            assertThat(rt.redis.opsForValue().get(key)).isEqualTo("tok-a");
            // Then the owner refreshes and unlocks
            assertThat(rt.smState.refreshLock(key, 30, "tok-a")).isTrue();
            rt.smState.unlock(key, "tok-a");
            assertThat(rt.redis.opsForValue().get(key)).isNull();
        }
    }
}
