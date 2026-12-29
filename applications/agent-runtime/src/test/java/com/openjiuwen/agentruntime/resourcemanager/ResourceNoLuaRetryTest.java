/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.openjiuwen.agentruntime.sessionmanager.SessionNoLua.WatchError;

/**
 * Retry and concurrency contract of {@link ResourceNoLua}, pinned to agent_runtime/resource_manager/no_lua.py
 * ({@code _retry}) and service/context/redis_compat.py ({@code backoff_delay}).
 *
 * <p>Python contract (code repository, unverified against a tagged release): every WATCH handler retries only
 * {@code WatchError}, at most 5 attempts ({@code _WARM_ATTEMPTS} / {@code _COLD_ATTEMPTS}), with full-jitter
 * backoff {@code [0, min(2 ms * 2^attempt, 50 ms))} between attempts, and re-raises the last
 * {@code WatchError} when the attempts run out. There is no in-process per-scope serialization in the RM
 * handlers (only {@code SessionNoLua.route_place} has one), so the Java port has none either. An exhausted
 * {@code WatchError} is not one of the connection-level errors that session_manager/handlers.py maps to 503
 * STATE_UNAVAILABLE; it reaches the framework fallback, which renders {@code internal} (500) in both ports.
 *
 * <p>Contention is injected deterministically: a proxy around the Redis client rewrites a watched key from
 * another connection right before {@code MULTI}, so the following {@code EXEC} aborts.
 *
 * @since 2026-12-18
 */
class ResourceNoLuaRetryTest {
    private static final long NOW = 1_000_000L;

    private static final String SCOPE = "sc";

    /** Python {@code _WARM_ATTEMPTS} / {@code _COLD_ATTEMPTS}. */
    private static final int PY_ATTEMPTS = 5;

    private static RmRedisFixture fixture;

    private final RMKeys keys = new RMKeys(RmRedisFixture.PREFIX);

    private ThreadPoolExecutor noiseWriter;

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
        noiseWriter = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16),
            r -> new Thread(r, "rm-no-lua-noise-writer"));
    }

    @AfterEach
    void tearDown() {
        noiseWriter.shutdownNow();
    }

    private void seedScope(int maxPods) {
        Map<String, Object> cfg = new HashMap<>();
        cfg.put("max_pods", maxPods);
        cfg.put("pod_ttl", 300);
        cfg.put("min_idle_pods", 0);
        fixture.state(false).saveScopeConfig(SCOPE, cfg);
    }

    private void seedPod(String podId) {
        fixture.state(false).registerPod(podId, SCOPE, "http://" + podId, "ip", "ns", "v1", "tok-reg", false, NOW,
            1, "/h", false);
    }

    /**
     * Client proxy: before each of the first {@code conflicts} MULTIs, {@code noise} rewrites a watched key on
     * another connection (another thread, so it is not the session-bound connection), which aborts the EXEC.
     */
    private final class Contention {
        final AtomicInteger multis = new AtomicInteger();

        final ResourceNoLua noLua;

        Contention(int conflicts, Runnable noise) {
            StringRedisTemplate template = fixture.redis();
            InvocationHandler client = (proxy, method, args) -> {
                if ("execute".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof SessionCallback<?> inner) {
                    return template.execute(new SessionCallback<Object>() {
                        @Override
                        public <K, V> Object execute(RedisOperations<K, V> operations) {
                            return inner.execute(withNoiseBeforeMulti(operations, conflicts, noise));
                        }
                    });
                }
                return invoke(template, method, args);
            };
            noLua = new ResourceNoLua(proxy(client), keys);
        }

        @SuppressWarnings("unchecked")
        private <K, V> RedisOperations<K, V> withNoiseBeforeMulti(RedisOperations<K, V> ops, int conflicts,
                                                                  Runnable noise) {
            InvocationHandler handler = (proxy, method, args) -> {
                if ("multi".equals(method.getName()) && multis.incrementAndGet() <= conflicts) {
                    CompletableFuture.runAsync(noise, noiseWriter).join();
                }
                return invoke(ops, method, args);
            };
            return (RedisOperations<K, V>) Proxy.newProxyInstance(RedisOperations.class.getClassLoader(),
                new Class<?>[] {RedisOperations.class}, handler);
        }
    }

    @SuppressWarnings("unchecked")
    private static RedisOperations<String, String> proxy(InvocationHandler handler) {
        return (RedisOperations<String, String>) Proxy.newProxyInstance(RedisOperations.class.getClassLoader(),
            new Class<?>[] {RedisOperations.class}, handler);
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException exc) {
            throw exc.getCause();
        }
    }

    private Runnable touchConfig() {
        AtomicInteger n = new AtomicInteger();
        return () -> fixture.redis().opsForHash().put(keys.scopeConfig(SCOPE), "noise",
            String.valueOf(n.incrementAndGet()));
    }

    private Runnable touchPodInfo(String podId) {
        AtomicInteger n = new AtomicInteger();
        return () -> fixture.redis().opsForHash().put(keys.podInfo(podId), "noise",
            String.valueOf(n.incrementAndGet()));
    }

    // ------------------------------------------------------------------ how many attempts, what is raised

    @Test
    void acquire_conflictOnEveryAttempt_raisesWatchErrorAfterFiveAttempts() {
        // Given a scope with room and a writer that rewrites scope:config before every MULTI
        seedScope(3);
        Contention c = new Contention(Integer.MAX_VALUE, touchConfig());
        // When / Then the last WatchError surfaces after exactly the Python attempt budget
        assertThatThrownBy(() -> c.noLua.acquire(SCOPE, "v1", "tok", NOW + 60, NOW))
            .isInstanceOf(WatchError.class);
        assertThat(c.multis.get()).isEqualTo(PY_ATTEMPTS);
        // and no aborted attempt left a placeholder behind
        assertThat(fixture.redis().opsForZSet().zCard(keys.scopeDeploying(SCOPE))).isZero();
    }

    @Test
    void acquire_conflictOnFirstFourAttempts_succeedsOnTheFifth() {
        // Given four conflicting writes, one less than the attempt budget
        seedScope(3);
        Contention c = new Contention(PY_ATTEMPTS - 1, touchConfig());
        // When
        List<String> ret = c.noLua.acquire(SCOPE, "v1", "tok", NOW + 60, NOW);
        // Then the fifth attempt commits exactly one placeholder
        assertThat(ret).containsExactly("need_deploy", "", "");
        assertThat(c.multis.get()).isEqualTo(PY_ATTEMPTS);
        assertThat(fixture.redis().opsForZSet().range(keys.scopeDeploying(SCOPE), 0, -1)).containsExactly("tok");
    }

    @Test
    void acquire_conflictOnReuseAttempts_popsTheIdlePodExactlyOnce() {
        // Given an idle warm pod and four conflicting writes on its info hash
        seedScope(3);
        seedPod("p1");
        fixture.state(false).release("p1", SCOPE, NOW);
        Contention c = new Contention(PY_ATTEMPTS - 1, touchPodInfo("p1"));
        // When
        List<String> ret = c.noLua.acquire(SCOPE, "v1", "tok", NOW + 60, NOW);
        // Then
        assertThat(ret).containsExactly("reuse", "p1", "http://p1");
        assertThat(c.multis.get()).isEqualTo(PY_ATTEMPTS);
        assertThat(fixture.redis().opsForSet().members(keys.scopeIdle(SCOPE))).isEmpty();
    }

    @Test
    void placeholder_conflictOnEveryAttempt_raisesWatchErrorAfterFiveAttempts() {
        // Given
        seedScope(3);
        Contention c = new Contention(Integer.MAX_VALUE, touchConfig());
        // When / Then
        assertThatThrownBy(() -> c.noLua.placeholder(SCOPE, "tok", NOW + 60, NOW)).isInstanceOf(WatchError.class);
        assertThat(c.multis.get()).isEqualTo(PY_ATTEMPTS);
    }

    @Test
    void register_conflictOnEveryAttempt_raisesWatchErrorAfterFiveAttempts() {
        // Given
        seedScope(3);
        Contention c = new Contention(Integer.MAX_VALUE, touchConfig());
        // When / Then
        assertThatThrownBy(() -> c.noLua.register("p1", SCOPE, "http://p1", "ip", "ns", "v1", "tok", "0", NOW, 1,
            "/h")).isInstanceOf(WatchError.class);
        assertThat(c.multis.get()).isEqualTo(PY_ATTEMPTS);
        assertThat(fixture.redis().opsForZSet().zCard(keys.scopePods(SCOPE))).isZero();
    }

    @Test
    void releaseAndPurge_conflictOnEveryAttempt_raiseWatchErrorAfterFiveAttempts() {
        // Given a registered pod whose info hash is rewritten before every MULTI
        seedScope(3);
        seedPod("p1");
        Contention release = new Contention(Integer.MAX_VALUE, touchPodInfo("p1"));
        Contention purge = new Contention(Integer.MAX_VALUE, touchPodInfo("p1"));
        // When / Then
        assertThatThrownBy(() -> release.noLua.release("p1", SCOPE, NOW)).isInstanceOf(WatchError.class);
        assertThat(release.multis.get()).isEqualTo(PY_ATTEMPTS);
        assertThatThrownBy(() -> purge.noLua.purge("p1")).isInstanceOf(WatchError.class);
        assertThat(purge.multis.get()).isEqualTo(PY_ATTEMPTS);
        assertThat(fixture.redis().opsForSet().members(keys.scopeIdle(SCOPE))).isEmpty();
        assertThat(fixture.redis().opsForZSet().range(keys.scopePods(SCOPE), 0, -1)).containsExactly("p1");
    }

    @Test
    void deployFollowerGate_conflictOnEveryAttempt_raisesWatchErrorAfterFiveAttempts() {
        // Given a waiting room whose zset is rewritten (a far-future noise member) before every MULTI
        String key = keys.scopeDeployFollowers(SCOPE);
        AtomicInteger n = new AtomicInteger();
        Contention c = new Contention(Integer.MAX_VALUE,
            () -> fixture.redis().opsForZSet().add(key, "noise-" + n.incrementAndGet(), NOW + 3600));
        // When / Then
        assertThatThrownBy(() -> c.noLua.deployFollowerGate(SCOPE, "f1", 100, NOW + 60, NOW))
            .isInstanceOf(WatchError.class);
        assertThat(c.multis.get()).isEqualTo(PY_ATTEMPTS);
        assertThat(fixture.redis().opsForZSet().score(key, "f1")).isNull();
    }

    // ------------------------------------------------------------------ truly parallel callers

    /**
     * Stress: rounds of truly parallel acquires (start barrier) on one scope. Each outcome is a placeholder,
     * max_reached, or an exhausted WatchError (the Python outcome too - no per-scope serialization in either
     * port; real threads simply reach it far more often than the fakeredis-backed Python test). The gate never
     * oversells, an aborted attempt never leaves a placeholder, and serial callers afterwards converge to
     * exactly max_pods placeholders.
     *
     * <p>jedis-mock (1.1.22) also aborts a WATCH when another client runs a ZREMRANGEBYSCORE that removes
     * nothing (it rewrites the sorted set unconditionally), while real Redis only signals a modified key when
     * members are removed. Every acquire starts with that cleanup on the deploying key, so contention here is
     * higher than on real Redis; the invariants are the same.
     */
    @Test
    void acquire_trulyParallelRounds_neverOversellAndConverge() throws Exception {
        int threads = 16;
        int maxPods = 4;
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(threads), r -> new Thread(r, "rm-acquire-stress"));
        try {
            for (int round = 0; round < 15; round++) {
                // Given
                fixture.flushAll();
                seedScope(maxPods);
                ResourceState rm = fixture.state(false);
                List<String> outcomes = Collections.synchronizedList(new ArrayList<>());
                CountDownLatch start = new CountDownLatch(1);
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    String token = "r" + round + "-t" + i;
                    futures.add(CompletableFuture.runAsync(() -> {
                        awaitQuietly(start);
                        try {
                            outcomes.add(rm.acquire(SCOPE, "v1", token).get(0));
                        } catch (WatchError exc) {
                            outcomes.add("watch_error");
                        }
                    }, pool));
                }
                // When
                start.countDown();
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(30, TimeUnit.SECONDS);
                // Then
                long placed = outcomes.stream().filter("need_deploy"::equals).count();
                assertThat(outcomes).hasSize(threads)
                    .allMatch(o -> List.of("need_deploy", "max_reached", "watch_error").contains(o));
                assertThat(placed).isLessThanOrEqualTo(maxPods);
                assertThat(rm.deployingCount(SCOPE)).isEqualTo(placed);
                for (int i = 0; i < maxPods; i++) {
                    rm.acquire(SCOPE, "v1", "serial-" + round + "-" + i);
                }
                assertThat(rm.deployingCount(SCOPE)).isEqualTo(maxPods);
            }
        } finally {
            pool.shutdownNow();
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
}
