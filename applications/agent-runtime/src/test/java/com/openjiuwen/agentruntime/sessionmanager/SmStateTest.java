/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.openjiuwen.agentruntime.RedisLuaMode;
import com.openjiuwen.agentruntime.Util;

/**
 * Port of agent_runtime/tests/session_manager/test_sm_state.py: Redis-side assertions of the SM
 * state layer (LUA_ROUTE_PLACE / EVICT / REBIND / TOUCH / SWEEP_IDLE_NOTIFY / REGISTER_POD) in the
 * default (Lua) mode, covering HLD scenarios A (affinity renewal), B (first-fit placement), C
 * (need_acquire decision) and F (scope_full). Shared example config: scope_concurrency=3,
 * pod_concurrency=2, max_pods=2, session_ttl=60.
 *
 * <p>Not ported: {@code test_scope_id_charset_rejects_separator} (routing.py, other owner) and
 * {@code test_now_ts_monotonic_seconds} (util.py, other owner).
 *
 * @since 2026-12-18
 */
class SmStateTest {
    /** scope_id is pushed by config_sync; the test uses a literal. */
    private static final String SCOPE = "grp-bot";

    private static final long NOW = 1_000_000L;

    private SmRedisFixture fixture;

    private StringRedisTemplate redis;

    private SessionState sm;

    private SMKeys k;

    @BeforeEach
    void setUp() throws IOException {
        RedisLuaMode.clearDefault();
        fixture = SmRedisFixture.start();
        redis = fixture.redis();
        k = new SMKeys(SmRedisFixture.PREFIX);
        sm = new SessionState(redis, k);
    }

    @AfterEach
    void tearDown() throws IOException {
        fixture.close();
    }

    /** Preset: the scope already has pod_1 (join order 1) and sess_1 is placed on it (1/2 used). */
    private void placed() {
        sm.registerPod(SCOPE, "pod_1", "http://10.0.0.1:8080/sse", "ver1");
        SessionState.RoutePlaceResult r = sm.routePlace("sess_1", SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("placed", "pod_1"));
    }

    private long scard(String key) {
        Long size = redis.opsForSet().size(key);
        return size == null ? 0 : size;
    }

    private boolean exists(String key) {
        return Boolean.TRUE.equals(redis.hasKey(key));
    }

    // ---------------------------------------------------------------- scenario A: affinity renewal

    @Test
    void routePlace_affinityHit_refreshesWithoutRetakingQuota() {
        // Given
        placed();
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("sess_1", SCOPE, NOW + 120, 60, 3, 2, 2, NOW + 1);
        // Then the expiry is refreshed to the passed value; scope / pod sets are unchanged
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("refresh", "pod_1"));
        assertThat(redis.opsForHash().get(k.session("sess_1"), "expiry")).isEqualTo(String.valueOf(NOW + 120));
        assertThat(scard(k.scopeSessions(SCOPE))).isEqualTo(1);
    }

    // ---------------------------------------------------------------- scenario B: first-fit placement

    @Test
    void routePlace_existingPodWithRoom_placesAndWritesFourPlaces() {
        // Given
        placed();
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("sess_2", SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        // Then all four places agree (invariant 1)
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("placed", "pod_1"));
        assertThat(scard(k.scopeSessions(SCOPE))).isEqualTo(2);
        assertThat(scard(k.podSessions(SCOPE, "pod_1"))).isEqualTo(2);
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "sess_2")).isEqualTo((double) (NOW + 60));
        Map<Object, Object> binding = redis.opsForHash().entries(k.session("sess_2"));
        assertThat(binding).containsEntry("pod_id", "pod_1").containsEntry("session_ttl", "60");
    }

    @Test
    void routePlace_twoPodsWithRoom_prefersEarliestPod() {
        // Given two Pods with room
        sm.registerPod(SCOPE, "pod_1", "http://10.0.0.1:8080/sse", "ver1");
        sm.registerPod(SCOPE, "pod_2", "http://10.0.0.2:8080/sse", "ver1");
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("sess_1", SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        // Then first-fit picks the earlier join order (load packing, helps scale-in)
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("placed", "pod_1"));
    }

    @Test
    void routePlace_reusePodMarkedIdle_clearsIdleNotified() {
        // Given a Pod previously marked idle
        sm.registerPod(SCOPE, "pod_1", "http://10.0.0.1:8080/sse", "ver1");
        redis.opsForValue().set(k.podIdleNotified(SCOPE, "pod_1"), "1", Duration.ofSeconds(60));
        // When
        sm.routePlace("sess_1", SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        // Then the idle marker is invalidated
        assertThat(exists(k.podIdleNotified(SCOPE, "pod_1"))).isFalse();
    }

    // ---------------------------------------------------------------- scenario C: need_acquire

    @Test
    void routePlace_podsFullBelowMaxPods_returnsNeedAcquire() {
        // Given the only Pod is full
        sm.registerPod(SCOPE, "pod_1", "http://10.0.0.1:8080/sse", "ver1");
        for (String sid : new String[] {"sess_1", "sess_2"}) {
            sm.routePlace(sid, SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        }
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("sess_3", SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        // Then
        assertThat(r.action()).isEqualTo("need_acquire");
    }

    @Test
    void routePlace_podsFullAtMaxPods_returnsScopeFull() {
        // Given max_pods Pods, all full
        sm.registerPod(SCOPE, "pod_1", "http://10.0.0.1:8080/sse", "ver1");
        sm.registerPod(SCOPE, "pod_2", "http://10.0.0.2:8080/sse", "ver1");
        for (String sid : new String[] {"sess_1", "sess_2", "sess_3", "sess_4"}) {
            sm.routePlace(sid, SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        }
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("sess_5", SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        // Then
        assertThat(r.action()).isEqualTo("scope_full");
    }

    // ---------------------------------------------------------------- scenario F: scope gate

    @Test
    void routePlace_sessionsAtScopeConcurrency_returnsScopeFull() {
        // Given scope_concurrency=1 and one placed session
        sm.registerPod(SCOPE, "pod_1", "http://10.0.0.1:8080/sse", "ver1");
        sm.routePlace("sess_1", SCOPE, NOW + 60, 60, 1, 2, 1, NOW);
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("sess_2", SCOPE, NOW + 60, 60, 1, 2, 1, NOW);
        // Then the gate applies regardless of Pod room
        assertThat(r.action()).isEqualTo("scope_full");
    }

    // ---------------------------------------------------------------- lazy reclaim

    @Test
    void routePlace_expiredBinding_reclaimsThenRetryPlaces() {
        // Given a binding whose expiry (NOW+60) has passed
        placed();
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("sess_1", SCOPE, NOW + 200, 60, 3, 2, 2, NOW + 100);
        // Then the old binding is cleared from all four places and rebind is returned
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("rebind", ""));
        assertThat(exists(k.session("sess_1"))).isFalse();
        assertThat(scard(k.scopeSessions(SCOPE))).isZero();
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "sess_1")).isNull();
        // When the handler retries (same first-fit scope)
        r = sm.routePlace("sess_1", SCOPE, NOW + 200, 60, 3, 2, 2, NOW + 100);
        // Then it places normally; the old quota was released
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("placed", "pod_1"));
        assertThat(scard(k.scopeSessions(SCOPE))).isEqualTo(1);
    }

    @Test
    void routePlace_podRegistrationGone_returnsRebind() {
        // Given a live binding whose Pod registration was removed (after notify_pod_dead)
        placed();
        redis.delete(k.podInfo(SCOPE, "pod_1"));
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("sess_1", SCOPE, NOW + 200, 60, 3, 2, 2, NOW);
        // Then
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("rebind", ""));
        assertThat(exists(k.session("sess_1"))).isFalse();
    }

    @Test
    void routePlace_scopeMismatch_reclaimsOldBindingAndReturnsRebind() {
        // Given
        placed();
        // When the passed scope differs from the bound scope
        SessionState.RoutePlaceResult r = sm.routePlace("sess_1", "scope-other", NOW + 200, 60, 3, 2, 2, NOW);
        // Then the old scope quota is released and the new scope is not touched
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("rebind", ""));
        assertThat(scard(k.scopeSessions(SCOPE))).isZero();
        assertThat(exists(k.session("sess_1"))).isFalse();
    }

    @Test
    void teardownPaths_evictTouchAndReclaim_createNoWaiterOrFreeKeys() {
        // Given
        placed();
        // When touch lazily evicts, route reclaims then re-places, and evict runs
        sm.touch("sess_1", NOW + 100, 60);
        sm.routePlace("sess_1", SCOPE, NOW + 200, 60, 3, 2, 2, NOW + 100);
        sm.routePlace("sess_1", SCOPE, NOW + 200, 60, 3, 2, 2, NOW + 100);
        sm.registerPod(SCOPE, "pod_2", "http://10.0.0.2:8080/sse", "ver1");
        sm.routePlace("sess_2", SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        sm.evict("sess_2");
        // Then no waiters ZSET or free-channel key is created
        assertThat(redis.keys("*:waiters")).isEmpty();
        assertThat(redis.keys("*:free")).isEmpty();
    }

    // ---------------------------------------------------------------- EVICT

    @Test
    void evict_placedSession_removesFourPlaces() {
        // Given
        placed();
        // When
        Map<String, String> result = sm.evict("sess_1").orElseThrow();
        // Then
        assertThat(result).isEqualTo(Map.of("scope_id", SCOPE, "pod_id", "pod_1", "remaining", "0"));
        assertThat(exists(k.session("sess_1"))).isFalse();
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "sess_1")).isNull();
        assertThat(scard(k.scopeSessions(SCOPE))).isZero();
        assertThat(scard(k.podSessions(SCOPE, "pod_1"))).isZero();
    }

    @Test
    void evict_missingSession_returnsEmpty() {
        // Given nothing / When / Then
        assertThat(sm.evict("nope")).isEmpty();
    }

    // ---------------------------------------------------------------- TOUCH (scenario E)

    @Test
    void touch_liveSession_refreshesTtlFromHash() {
        // Given
        placed();
        // When
        SessionState.TouchResult r = sm.touch("sess_1", NOW + 10, 60);
        // Then session_ttl is read in place: expiry = now + 60 = NOW + 70; quota unchanged
        assertThat(r).isEqualTo(new SessionState.TouchResult(true, "pod_1"));
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "sess_1")).isEqualTo((double) (NOW + 70));
        assertThat(scard(k.scopeSessions(SCOPE))).isEqualTo(1);
    }

    @Test
    void touch_missingSession_returnsFalseAndEmptyPod() {
        // Given nothing / When
        SessionState.TouchResult r = sm.touch("nope", NOW);
        // Then
        assertThat(r).isEqualTo(new SessionState.TouchResult(false, ""));
    }

    @Test
    void touch_expiredSession_evictsLazily() {
        // Given
        placed();
        // When
        SessionState.TouchResult r = sm.touch("sess_1", NOW + 61, 60);
        // Then
        assertThat(r.touched()).isFalse();
        assertThat(exists(k.session("sess_1"))).isFalse();
        assertThat(scard(k.scopeSessions(SCOPE))).isZero();
    }

    // ---------------------------------------------------------------- SWEEP_IDLE_NOTIFY (scenario D)

    @Test
    void sweepIdleNotify_emptyPod_notifiesOnceAndLeavesCandidates() {
        // Given an emptied Pod
        placed();
        sm.evict("sess_1");
        // When / Then: notified once, atomically removed from the first-fit candidates
        assertThat(sm.sweepIdleNotify(SCOPE, "pod_1")).isTrue();
        assertThat(redis.opsForZSet().score(k.scopePods(SCOPE), "pod_1")).isNull();
        // Dedup: the second call does not notify again
        assertThat(sm.sweepIdleNotify(SCOPE, "pod_1")).isFalse();
    }

    @Test
    void sweepIdleNotify_busyPod_skipsWithoutZrem() {
        // Given
        placed();
        // When / Then
        assertThat(sm.sweepIdleNotify(SCOPE, "pod_1")).isFalse();
        assertThat(redis.opsForZSet().score(k.scopePods(SCOPE), "pod_1")).isNotNull();
    }

    // ---------------------------------------------------------------- REGISTER_POD

    @Test
    void registerPod_newPods_writesThreePlacesWithIncreasingJoinOrder() {
        // Given / When
        sm.registerPod(SCOPE, "pod_9", "http://10.0.0.9:8080/sse", "verX");
        // Then
        assertThat(redis.opsForZSet().score(k.scopePods(SCOPE), "pod_9")).isEqualTo(1.0);
        assertThat(redis.opsForSet().isMember(k.podsRegistered(), SCOPE + ":pod_9")).isTrue();
        assertThat(redis.opsForSet().isMember(k.podScopes("pod_9"), SCOPE)).isTrue();
        Map<Object, Object> info = redis.opsForHash().entries(k.podInfo(SCOPE, "pod_9"));
        assertThat(info).containsEntry("sse_url", "http://10.0.0.9:8080/sse").containsEntry("deploy_ver", "verX");
        // When a second Pod joins, its join order increments
        sm.registerPod(SCOPE, "pod_10", "http://10.0.0.10:8080/sse", "verX");
        assertThat(redis.opsForZSet().score(k.scopePods(SCOPE), "pod_10")).isEqualTo(2.0);
        assertThat(sm.scopePodIds(SCOPE)).contains("pod_9", "pod_10");
    }

    // ---------------------------------------------------------------- rubble self-defence

    @Test
    void evict_rubbleHash_selfHealsAndWarns() {
        // Given a half-built hash holding only expiry (callback landing on a naturally evicted session)
        redis.opsForHash().put(k.session("s-rubble"), "expiry", "1");
        redis.opsForZSet().add(k.sessionExpiry(), "s-rubble", 1);
        ListAppender<ILoggingEvent> logs = SmRedisFixture.captureLogs(SessionState.class);
        try {
            // When
            var result = sm.evict("s-rubble");
            // Then it does not raise, cleans its two places and leaves a WARNING trace
            assertThat(result).isEmpty();
            assertThat(exists(k.session("s-rubble"))).isFalse();
            assertThat(redis.opsForZSet().score(k.sessionExpiry(), "s-rubble")).isNull();
            assertThat(SmRedisFixture.messages(logs)).anyMatch(m -> m.contains("rubble"));
        } finally {
            SmRedisFixture.releaseLogs(SessionState.class, logs);
        }
    }

    @Test
    void touch_rubbleHash_selfHealsAndReportsAbsent() {
        // Given variant one: only scope_id (pod_id / expiry missing)
        redis.opsForHash().put(k.session("s-rubble-t1"), "scope_id", SCOPE);
        redis.opsForZSet().add(k.sessionExpiry(), "s-rubble-t1", 1);
        // When / Then
        assertThat(sm.touch("s-rubble-t1", Util.nowTs())).isEqualTo(new SessionState.TouchResult(false, ""));
        assertThat(exists(k.session("s-rubble-t1"))).isFalse();
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "s-rubble-t1")).isNull();

        // Given variant two: scope_id / pod_id present but expiry missing
        redis.opsForHash().putAll(k.session("s-rubble-t2"), Map.of("scope_id", SCOPE, "pod_id", "pod_9"));
        // When / Then
        assertThat(sm.touch("s-rubble-t2", Util.nowTs())).isEqualTo(new SessionState.TouchResult(false, ""));
        assertThat(exists(k.session("s-rubble-t2"))).isFalse();
    }

    @Test
    void routePlace_rubbleHash_selfHealsAndFallsThroughToPlacement() {
        // Given a half-built hash: scope_id right but pod_id and expiry missing
        sm.registerPod(SCOPE, "pod_rp", "http://10.0.0.9:8080/sse", "verX");
        redis.opsForHash().put(k.session("s-rubble-rp"), "scope_id", SCOPE);
        redis.opsForZSet().add(k.sessionExpiry(), "s-rubble-rp", 1);
        long now = Util.nowTs();
        // When
        SessionState.RoutePlaceResult r = sm.routePlace("s-rubble-rp", SCOPE, now + 60, 60, 3, 2, 2, now);
        // Then after the cleanup a fresh placement must happen, overwriting all four fields
        assertThat(r).isEqualTo(new SessionState.RoutePlaceResult("placed", "pod_rp"));
        Map<Object, Object> info = redis.opsForHash().entries(k.session("s-rubble-rp"));
        assertThat(info).containsEntry("scope_id", SCOPE).containsEntry("pod_id", "pod_rp")
            .containsKeys("expiry", "session_ttl");
    }

    // ---------------------------------------------------------------- LUA_REBIND

    @Test
    void rebind_placedFrom_movesFourPlacesAndRefreshesTtl() {
        // Given sess_1 placed on pod_1 (expiry=NOW+60, ttl=60)
        placed();
        // When
        Map<String, String> result = sm.rebind("sess_1", "web_real_1", NOW + 5);
        // Then set members are renamed (count unchanged)
        assertThat(result).containsEntry("action", "rebound").containsEntry("scope_id", SCOPE)
            .containsEntry("pod_id", "pod_1");
        assertThat(scard(k.scopeSessions(SCOPE))).isEqualTo(1);
        assertThat(redis.opsForSet().members(k.scopeSessions(SCOPE))).containsExactly("web_real_1");
        assertThat(redis.opsForSet().members(k.podSessions(SCOPE, "pod_1"))).containsExactly("web_real_1");
        // And the hash moved with the expiry refreshed (NOW+5 + 60, ttl read from the from-hash)
        Map<Object, Object> binding = redis.opsForHash().entries(k.session("web_real_1"));
        assertThat(binding).containsEntry("scope_id", SCOPE).containsEntry("pod_id", "pod_1")
            .containsEntry("expiry", String.valueOf(NOW + 5 + 60)).containsEntry("session_ttl", "60");
        assertThat(exists(k.session("sess_1"))).isFalse();
        // And the ZSET member is renamed
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "sess_1")).isNull();
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "web_real_1")).isEqualTo((double) (NOW + 65));
    }

    @Test
    void rebind_fromMissing_returnsNoop() {
        // Given nothing / When
        Map<String, String> result = sm.rebind("ghost", "web_real_1", NOW);
        // Then idempotent noop
        assertThat(result).containsEntry("action", "noop");
        assertThat(exists(k.session("web_real_1"))).isFalse();
    }

    @Test
    void rebind_sameId_returnsNoop() {
        // Given
        placed();
        // When
        Map<String, String> result = sm.rebind("sess_1", "sess_1", NOW + 5);
        // Then
        assertThat(result).containsEntry("action", "noop");
        assertThat(scard(k.scopeSessions(SCOPE))).isEqualTo(1);
    }

    @Test
    void rebind_emptyTo_evicts() {
        // Given
        placed();
        // When to is empty (create failed: release the slot at once)
        Map<String, String> result = sm.rebind("sess_1", "", NOW + 5);
        // Then
        assertThat(result).containsEntry("action", "evicted").containsEntry("scope_id", SCOPE)
            .containsEntry("pod_id", "pod_1");
        assertThat(scard(k.scopeSessions(SCOPE))).isZero();
        assertThat(scard(k.podSessions(SCOPE, "pod_1"))).isZero();
        assertThat(exists(k.session("sess_1"))).isFalse();
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "sess_1")).isNull();
    }

    @Test
    void rebind_toAlreadyBound_clearsFromAndKeepsTo() {
        // Given sess_1 on pod_1 (1/2) and web_real_1 placed first by chat.send (2/2)
        placed();
        SessionState.RoutePlaceResult r = sm.routePlace("web_real_1", SCOPE, NOW + 60, 60, 3, 2, 2, NOW);
        assertThat(r.action()).isEqualTo("placed");
        // When
        Map<String, String> result = sm.rebind("sess_1", "web_real_1", NOW + 5);
        // Then from is cleared from all places and the to binding is kept unchanged
        assertThat(result).containsEntry("action", "overtaken");
        assertThat(exists(k.session("sess_1"))).isFalse();
        assertThat(redis.opsForZSet().score(k.sessionExpiry(), "sess_1")).isNull();
        assertThat(redis.opsForHash().get(k.session("web_real_1"), "expiry")).isEqualTo(String.valueOf(NOW + 60));
        assertThat(scard(k.scopeSessions(SCOPE))).isEqualTo(1);
    }

    @Test
    void rebind_boundPodGone_fallsBackToEvict() {
        // Given the bound Pod registration vanished (notify_pod_dead window)
        placed();
        redis.delete(k.podInfo(SCOPE, "pod_1"));
        // When
        Map<String, String> result = sm.rebind("sess_1", "web_real_1", NOW + 5);
        // Then only from is cleared; no dead binding is created
        assertThat(result).containsEntry("action", "evicted");
        assertThat(exists(k.session("web_real_1"))).isFalse();
        assertThat(scard(k.scopeSessions(SCOPE))).isZero();
    }

    @Test
    void rebind_rubbleHash_selfHealsAndWarns() {
        // Given a half-built hash
        redis.opsForHash().put(k.session("s-rubble-rb"), "scope_id", SCOPE);
        redis.opsForZSet().add(k.sessionExpiry(), "s-rubble-rb", 1);
        ListAppender<ILoggingEvent> logs = SmRedisFixture.captureLogs(SessionState.class);
        try {
            // When
            Map<String, String> result = sm.rebind("s-rubble-rb", "web_real_1", NOW);
            // Then
            assertThat(result).containsEntry("action", "rubble");
            assertThat(exists(k.session("s-rubble-rb"))).isFalse();
            assertThat(redis.opsForZSet().score(k.sessionExpiry(), "s-rubble-rb")).isNull();
            assertThat(SmRedisFixture.messages(logs)).anyMatch(m -> m.contains("rubble"));
        } finally {
            SmRedisFixture.releaseLogs(SessionState.class, logs);
        }
    }

    @Test
    void rebind_expiredUnsweptFrom_stillMovesWithFreshTtl() {
        // Given
        placed();
        // When from expired long ago but was not swept yet (slow create)
        Map<String, String> result = sm.rebind("sess_1", "web_real_1", NOW + 3600);
        // Then the affinity still holds and to gets a fresh TTL; slot count unchanged
        assertThat(result).containsEntry("action", "rebound");
        assertThat(redis.opsForHash().get(k.session("web_real_1"), "expiry"))
            .isEqualTo(String.valueOf(NOW + 3600 + 60));
        assertThat(scard(k.scopeSessions(SCOPE))).isEqualTo(1);
    }

    @Test
    void rebind_bindingWithOwnTtl_reusesThatTtl() {
        // Given a binding with session_ttl=120
        sm.registerPod(SCOPE, "pod_t", "http://10.0.0.3:8080/sse", "ver1");
        sm.routePlace("sess_t", SCOPE, NOW + 120, 120, 3, 2, 2, NOW);
        // When
        Map<String, String> result = sm.rebind("sess_t", "web_real_t", NOW + 5, 60);
        // Then the TTL of the binding itself is used, not the default
        assertThat(result).containsEntry("action", "rebound");
        Map<Object, Object> binding = redis.opsForHash().entries(k.session("web_real_t"));
        assertThat(binding).containsEntry("expiry", String.valueOf(NOW + 5 + 120))
            .containsEntry("session_ttl", "120");
    }
}
