/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.map;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/**
 * Port of the sweeper parts of tests/integration/test_multi_replica.py
 * ({@code test_sweeper_skips_when_other_replica_holds_tick}, {@code test_concurrent_sweepers_converge_clean}).
 *
 * <p>The two replicas share one Redis; here they are two {@link SessionSweeper} instances over the same state.
 *
 * @since 2026-12-18
 */
class SessionSweeperTest {
    private static void expire(SmRuntimeFixture rt, String sid) {
        long past = Instant.now().getEpochSecond() - 999;
        rt.redis.opsForZSet().add(rt.smState.k().sessionExpiry(), sid, past);
        rt.redis.opsForHash().put(rt.smState.k().session(sid), "expiry", String.valueOf(past));
    }

    @Test
    void sweepOnce_otherReplicaHoldsTickLock_skipsThenSweepsAfterRelease() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: an expired session and the sweep lock held by another replica
            rt.seedTemplate(map());
            rt.route("s1");
            expire(rt, "s1");
            String lockKey = rt.smState.k().lockSweep();
            rt.redis.opsForValue().setIfAbsent(lockKey, "replica-b", Duration.ofSeconds(30));
            // When
            rt.smSweeper.sweepOnce();
            // Then: the session is not swept by mistake
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isEqualTo(1L);
            // When: the lock is released
            rt.redis.delete(lockKey);
            rt.smSweeper.sweepOnce();
            // Then
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isZero();
        }
    }

    @Test
    void sweepOnce_twoReplicasConcurrently_convergeCleanAndReleaseLock() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full();
             SessionSweeper other = new SessionSweeper(rt.smState, rt.rmFacade, Clock.systemUTC())) {
            // Given
            rt.seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
            for (String sid : List.of("s1", "s2", "s3")) {
                rt.route(sid);
            }
            for (String sid : List.of("s1", "s2", "s3")) {
                expire(rt, sid);
            }
            Long registeredBefore = rt.redis.opsForSet().size(rt.smState.k().podsRegistered());
            ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(2));
            try {
                // When
                CompletableFuture<Void> a = CompletableFuture.runAsync(rt.smSweeper::sweepOnce, pool);
                CompletableFuture<Void> b = CompletableFuture.runAsync(other::sweepOnce, pool);
                CompletableFuture.allOf(a, b).get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            // Then: the tick winner swept everything (the loser skipped), the lock is released
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isZero();
            assertThat(rt.redis.opsForZSet().zCard(rt.smState.k().sessionExpiry())).isZero();
            assertThat(rt.redis.hasKey(rt.smState.k().lockSweep())).isFalse();
            // An empty-pod sweep never deletes pod registrations (invariant 5)
            assertThat(rt.redis.opsForSet().size(rt.smState.k().podsRegistered())).isEqualTo(registeredBefore);
        }
    }
}
