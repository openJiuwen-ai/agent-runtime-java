/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.openjiuwen.agentruntime.RedisLuaMode;

/**
 * Port of agent_runtime/tests/session_manager/test_sm_state_no_lua.py: the dual-mode (Lua / no
 * Lua) equivalence suite of the SM state layer. Every scenario runs once per mode with the same
 * invariant assertions:
 * <ul>
 * <li>placement writes all four places (session hash / scope:sessions / pod:sessions / expiry);</li>
 * <li>affinity refresh / dead and expired binding lazily reclaimed to rebind / rubble fall-through;</li>
 * <li>triple gate (scope_cc / pod_cc / max_pods) never oversells under concurrency;</li>
 * <li>rebind five outcomes (noop/rubble/evicted/overtaken/rebound);</li>
 * <li>touch lazy evict + in-place ttl; evict idempotent;</li>
 * <li>retry exhaustion raises WatchError (the 503 path).</li>
 * </ul>
 *
 * @since 2026-12-18
 */
class SmStateNoLuaTest {
    private static final long NOW = 1_000_000L;

    private SmRedisFixture fixture;

    private StringRedisTemplate redis;

    private SMKeys k;

    @BeforeEach
    void setUp() throws IOException {
        RedisLuaMode.clearDefault();
        fixture = SmRedisFixture.start();
        redis = fixture.redis();
        k = new SMKeys(SmRedisFixture.PREFIX);
    }

    @AfterEach
    void tearDown() throws IOException {
        fixture.close();
    }

    private SessionState sm(boolean useLua) {
        return new SessionState(redis, k, useLua);
    }

    private static SessionState.RoutePlaceResult res(String action, String pod) {
        return new SessionState.RoutePlaceResult(action, pod);
    }

    @ParameterizedTest(name = "useLua={0}")
    @ValueSource(booleans = {true, false})
    void routePlace_freshSession_writesAllFourPlaces(boolean useLua) {
        // Given
        SessionState sm = sm(useLua);
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("s1", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        // Then
        assertThat(r).isEqualTo(res("placed", "pod-a"));
        assertThat(sm.sessionHash("s1")).isEqualTo(Map.of("scope_id", "sc", "pod_id", "pod-a",
            "expiry", String.valueOf(NOW + 60), "session_ttl", "60"));
        assertThat(redis.opsForSet().members(k.scopeSessions("sc"))).containsExactly("s1");
        assertThat(redis.opsForSet().members(k.podSessions("sc", "pod-a"))).containsExactly("s1");
        assertThat(sm.sessionExpiryScore("s1")).contains((double) (NOW + 60));
    }

    @ParameterizedTest(name = "useLua={0}")
    @ValueSource(booleans = {true, false})
    void routePlace_affinityThenExpiredThenDeadPod_refreshesThenRebinds(boolean useLua) {
        // Given
        SessionState sm = sm(useLua);
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        sm.routePlace("s1", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        // When the affinity hits: renew only, no Pod change
        SessionState.RoutePlaceResult r = sm.routePlace("s1", "sc", NOW + 120, 45, 10, 2, 5, NOW);
        // Then
        assertThat(r).isEqualTo(res("refresh", "pod-a"));
        Map<String, String> h = sm.sessionHash("s1");
        assertThat(h).containsEntry("expiry", String.valueOf(NOW + 120)).containsEntry("session_ttl", "45");
        // When the binding expired: lazy reclaim to rebind (the caller retries and lands)
        redis.opsForHash().put(k.session("s1"), "expiry", String.valueOf(NOW - 1));
        r = sm.routePlace("s1", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        assertThat(r.action()).isEqualTo("rebind");
        assertThat(sm.sessionHash("s1")).isEmpty();
        r = sm.routePlace("s1", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        assertThat(r.action()).isEqualTo("placed");
        // When the binding is dead (Pod registration gone): rebind
        sm.cleanupPod("sc", "pod-a");
        r = sm.routePlace("s1", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        assertThat(r.action()).isEqualTo("rebind");
    }

    @ParameterizedTest(name = "useLua={0}")
    @ValueSource(booleans = {true, false})
    void routePlace_rubbleHash_selfCleansAndFallsThroughToPlacement(boolean useLua) {
        // Given rubble: hash exists but lacks scope/pod (a half-written external edit)
        SessionState sm = sm(useLua);
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        redis.opsForHash().put(k.session("bad"), "expiry", "123");
        redis.opsForZSet().add(k.sessionExpiry(), "bad", 123);
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("bad", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        // Then
        assertThat(r).isEqualTo(res("placed", "pod-a"));
        assertThat(sm.sessionHash("bad")).containsEntry("scope_id", "sc").containsEntry("pod_id", "pod-a");
    }

    @ParameterizedTest(name = "useLua={0}")
    @ValueSource(booleans = {true, false})
    void routePlace_gates_scopePodAndMaxPodsEnforced(boolean useLua) {
        // Given scope_cc=2
        SessionState sm = sm(useLua);
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        sm.routePlace("s1", "sc", NOW + 60, 60, 2, 10, 5, NOW);
        sm.routePlace("s2", "sc", NOW + 60, 60, 2, 10, 5, NOW);
        // When / Then
        assertThat(sm.routePlace("s3", "sc", NOW + 60, 60, 2, 10, 5, NOW).action()).isEqualTo("scope_full");
        // After a release a session can enter again
        sm.evict("s2");
        assertThat(sm.routePlace("s3", "sc", NOW + 60, 60, 2, 10, 5, NOW).action()).isEqualTo("placed");
        // pod_cc=1: s3 holds the only Pod -> need_acquire
        sm.evict("s1");
        assertThat(sm.routePlace("s4", "sc", NOW + 60, 60, 10, 1, 5, NOW).action()).isEqualTo("need_acquire");
        // sc2 has no Pod and max_pods=0 -> scope_full
        assertThat(sm.routePlace("s5", "sc2", NOW + 60, 60, 10, 1, 0, NOW).action()).isEqualTo("scope_full");
    }

    @ParameterizedTest(name = "useLua={0}")
    @ValueSource(booleans = {true, false})
    void touch_liveMissingAndExpired_readsTtlInPlaceAndEvictsLazily(boolean useLua) {
        // Given
        SessionState sm = sm(useLua);
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        sm.routePlace("s1", "sc", NOW + 60, 77, 10, 2, 5, NOW);
        // When / Then: ttl 77 read in place
        assertThat(sm.touch("s1", NOW + 1)).isEqualTo(new SessionState.TouchResult(true, "pod-a"));
        assertThat(sm.sessionExpiryScore("s1")).contains((double) (NOW + 1 + 77));
        // Missing
        assertThat(sm.touch("ghost", NOW).touched()).isFalse();
        // Expired -> lazy evict
        redis.opsForHash().put(k.session("s1"), "expiry", String.valueOf(NOW));
        assertThat(sm.touch("s1", NOW + 1).touched()).isFalse();
        assertThat(sm.sessionHash("s1")).isEmpty();
        assertThat(sm.scopeSessionCount("sc")).isZero();
    }

    @ParameterizedTest(name = "useLua={0}")
    @ValueSource(booleans = {true, false})
    void rebind_fiveStates_matchLuaSemantics(boolean useLua) {
        // Given
        SessionState sm = sm(useLua);
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        sm.registerPod("sc", "pod-b", "http://b", "v1");
        // noop: from does not exist
        assertThat(sm.rebind("gone", "x", NOW, 60)).containsEntry("action", "noop");
        // rebound: the four-place invariant moves as a whole + TTL refresh
        sm.routePlace("tmp1", "sc", NOW + 60, 33, 10, 2, 5, NOW);
        Map<String, String> r = sm.rebind("tmp1", "real1", NOW + 5, 60);
        assertThat(r).containsEntry("action", "rebound").containsEntry("pod_id", "pod-a");
        Map<String, String> h = sm.sessionHash("real1");
        assertThat(h).containsEntry("pod_id", "pod-a").containsEntry("session_ttl", "33")
            .containsEntry("expiry", String.valueOf(NOW + 5 + 33));
        assertThat(sm.sessionHash("tmp1")).isEmpty();
        assertThat(redis.opsForSet().members(k.scopeSessions("sc"))).contains("real1").doesNotContain("tmp1");
        assertThat(sm.sessionExpiryScore("real1")).contains((double) (NOW + 5 + 33));
        assertThat(sm.sessionExpiryScore("tmp1")).isEmpty();
        // Idempotent: replaying the same move -> noop
        assertThat(sm.rebind("tmp1", "real1", NOW, 60)).containsEntry("action", "noop");
        // overtaken: to already bound -> keep to, clear from only
        sm.routePlace("tmp2", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        sm.routePlace("real2", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        assertThat(sm.rebind("tmp2", "real2", NOW, 60)).containsEntry("action", "overtaken");
        assertThat(sm.sessionHash("tmp2")).isEmpty();
        assertThat(sm.sessionHash("real2").get("pod_id")).isIn("pod-a", "pod-b");
        // evicted: empty to (create failed)
        sm.routePlace("tmp3", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        r = sm.rebind("tmp3", "", NOW, 60);
        assertThat(r).containsEntry("action", "evicted").containsEntry("pod_id", "pod-a");
        assertThat(sm.sessionHash("tmp3")).isEmpty();
        // evicted: bound Pod registration gone
        sm.cleanupPod("sc", "pod-a");
        redis.opsForHash().putAll(k.session("tmp4"), Map.of("scope_id", "sc", "pod_id", "pod-a",
            "expiry", String.valueOf(NOW + 60), "session_ttl", "60"));
        r = sm.rebind("tmp4", "real4", NOW, 60);
        assertThat(r).containsEntry("action", "evicted").containsEntry("pod_id", "pod-a");
        assertThat(sm.sessionHash("tmp4")).isEmpty();
    }

    @ParameterizedTest(name = "useLua={0}")
    @ValueSource(booleans = {true, false})
    void evict_twiceAndRubble_idempotentAndSelfCleaning(boolean useLua) {
        // Given
        SessionState sm = sm(useLua);
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        sm.routePlace("s1", "sc", NOW + 60, 60, 10, 2, 5, NOW);
        // When / Then
        assertThat(sm.evict("s1")).contains(Map.of("scope_id", "sc", "pod_id", "pod-a", "remaining", "0"));
        assertThat(sm.evict("s1")).isEmpty();
        // Rubble: not raised, both places cleaned
        redis.opsForHash().put(k.session("bad"), "scope_id", "sc");
        redis.opsForZSet().add(k.sessionExpiry(), "bad", 1);
        assertThat(sm.evict("bad")).isEmpty();
        assertThat(sm.sessionHash("bad")).isEmpty();
        assertThat(sm.sessionExpiryScore("bad")).isEmpty();
    }

    @ParameterizedTest(name = "useLua={0}")
    @ValueSource(booleans = {true, false})
    void routePlace_fortyConcurrentRequests_neverOversells(boolean useLua) throws Exception {
        // Given 4 Pods, scope_cc=20, pod_cc=5
        SessionState sm = sm(useLua);
        for (int i = 0; i < 4; i++) {
            sm.registerPod("sc", "pod-" + i, "http://x", "v1");
        }
        final long scopeCc = 20;
        final long podCc = 5;
        AtomicInteger threadSeq = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(40, 40, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(40), r -> {
                Thread t = new Thread(r, "sm-oversell-test-" + threadSeq.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
        List<String[]> placed = new ArrayList<>();
        try {
            // When 40 requests race
            List<Future<String[]>> futures = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                String sid = "s" + i;
                futures.add(pool.submit(() -> {
                    SessionState.RoutePlaceResult r = sm.routePlace(sid, "sc", NOW + 60, 60, scopeCc, podCc, 6, NOW);
                    return new String[] {sid, r.action(), r.podId()};
                }));
            }
            for (Future<String[]> f : futures) {
                String[] row = getQuietly(f);
                if ("placed".equals(row[1])) {
                    placed.add(row);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        // Then SC=20 is filled exactly and no Pod exceeds PC
        assertThat(placed).hasSize(20);
        assertThat(sm.scopeSessionCount("sc")).isEqualTo(20);
        for (int i = 0; i < 4; i++) {
            assertThat(redis.opsForSet().members(k.podSessions("sc", "pod-" + i))).hasSizeLessThanOrEqualTo(5);
        }
        for (String[] row : placed) {
            assertThat(sm.sessionHash(row[0])).containsEntry("pod_id", row[2]);
            assertThat(sm.sessionExpiryScore(row[0])).isPresent();
        }
    }

    private static String[] getQuietly(Future<String[]> future)
        throws InterruptedException, ExecutionException, TimeoutException {
        return future.get(60, TimeUnit.SECONDS);
    }

    @Test
    void routePlace_contentionNeverResolves_raisesWatchErrorAfterHotAttempts() {
        // Given a no-Lua implementation rigged so that every round has no binding and every placement
        // conflicts (the Python test monkeypatches _binding_attempt / _placement_attempt)
        SessionState sm = sm(false);
        sm.registerPod("sc", "pod-a", "http://x", "v1");
        AtomicInteger calls = new AtomicInteger();
        SessionNoLua rigged = new SessionNoLua(redis, k) {
            @Override
            List<String> bindingAttempt(String skey, String sid, String scope, long expiry, long sttl, long now) {
                return SessionNoLua.NO_BINDING;
            }

            @Override
            List<String> placementAttempt(String skey, String sid, String scope, long expiry, long sttl,
                long scopeCc, long podCc, long maxPods) {
                calls.incrementAndGet();
                throw new SessionNoLua.WatchError("rigged contention");
            }
        };
        // When / Then retries are exhausted and the WatchError surfaces (handler maps it to 503)
        assertThatThrownBy(() -> rigged.dispatch(LuaScripts.LUA_ROUTE_PLACE, "s1", "sc", NOW + 60, 60, 10, 2, 5, NOW))
            .isInstanceOf(SessionNoLua.WatchError.class);
        assertThat(calls.get()).isGreaterThanOrEqualTo(SessionNoLua.HOT_ATTEMPTS);
    }
}
