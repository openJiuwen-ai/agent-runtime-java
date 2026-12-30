/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Verifies Redis-backed permission hold sharing across scheduler replicas.
 *
 * @since 0.1.6
 */
class CronRedisParityTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void triggerRunNow_pendingHoldOtherReplica_reusesSession() throws Exception {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        insertJob(repository, "job-hold", NOW.plusSeconds(3600));
        AtomicInteger openCallsB = new AtomicInteger();
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        CronExecutionClient clientB = new CronExecutionClient() {
            @Override
            public CronExecutionSession openSession(CronExecutionRequest request) {
                openCallsB.incrementAndGet();
                return new CronExecutionSession("cron-new", false, false);
            }

            @Override
            public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
                return CronExecutionResult.success("report");
            }
        };
        FakeRedis redis = new FakeRedis();
        CronScheduler replicaB = new CronScheduler(repository, clientB,
                message -> { }, new CronLiveHub(8), properties, FIXED_CLOCK, redis, "");
        CronScheduler replicaA = new CronScheduler(repository, new AwaitingClient(),
                message -> { }, new CronLiveHub(8), properties, FIXED_CLOCK, redis, "");
        replicaA.start();
        replicaB.start();
        try {
            CronJob job = repository.findById("job-hold").orElseThrow();
            CronScheduler.RunNowResult first = replicaA.triggerRunNow(job);
            assertThat(first.sessionId()).isEqualTo("cron-await");
            waitUntil(() -> "cron-await".equals(redis.get("gateway:cron_permission_hold:job-hold"))
                    && "job-hold".equals(
                    redis.get("gateway:cron_permission_hold_by_session:cron-await")));

            assertThat(redis.get("gateway:cron_active_session:job-hold")).isEqualTo("cron-await");
            assertThat(replicaB.activeSessionId("job-hold")).isEqualTo("cron-await");

            CronScheduler.RunNowResult reused = replicaB.triggerRunNow(job);
            assertThat(reused.awaitingApproval()).isTrue();
            assertThat(reused.reusedPendingSession()).isTrue();
            assertThat(reused.sessionId()).isEqualTo("cron-await");
            assertThat(openCallsB).hasValue(0);

            replicaA.markPermissionResumed("cron-await");
            assertThat(redis.get("gateway:cron_permission_hold:job-hold")).isNull();
            assertThat(redis.get("gateway:cron_permission_hold_by_session:cron-await")).isNull();
            assertThat(redis.get("gateway:cron_active_session:job-hold")).isNull();

            CronScheduler.RunNowResult fresh = replicaB.triggerRunNow(job);
            assertThat(fresh.sessionId()).isEqualTo("cron-new");
            assertThat(fresh.reusedPendingSession()).isFalse();
            assertThat(openCallsB).hasValue(1);
        } finally {
            replicaA.stop();
            replicaB.stop();
        }
    }

    @Test
    void tickOnce_remotePermissionHold_claimsButSkipsExecution() {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        insertJob(repository, "job-wake-hold", NOW);
        FakeRedis redis = new FakeRedis();
        redis.setex("gateway:cron_permission_hold:job-wake-hold", 300L, "cron-other");
        AtomicInteger openCalls = new AtomicInteger();
        CronExecutionClient client = new CronExecutionClient() {
            @Override
            public CronExecutionSession openSession(CronExecutionRequest request) {
                openCalls.incrementAndGet();
                return new CronExecutionSession("cron-should-not-open", false, false);
            }

            @Override
            public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
                return CronExecutionResult.success("unexpected");
            }
        };
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        CronScheduler scheduler = new CronScheduler(repository, client, message -> { },
                new CronLiveHub(8), properties, FIXED_CLOCK, redis, "");
        scheduler.start();
        try {
            assertThat(scheduler.tickOnce()).isEqualTo(1);
            assertThat(openCalls).hasValue(0);
            CronJob stored = repository.findById("job-wake-hold").orElseThrow();
            assertThat(stored.getNextRunAt()).isEqualTo(Instant.parse("2026-01-01T09:00:00Z"));
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void activeSession_isPublishedWhileRunningAndClearedOnFinish() throws Exception {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        insertJob(repository, "job-active", NOW.plusSeconds(3600));
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        CronExecutionClient client = new CronExecutionClient() {
            @Override
            public CronExecutionSession openSession(CronExecutionRequest request) {
                return new CronExecutionSession("cron-active", false, false);
            }

            @Override
            public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
                started.countDown();
                try {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    throw new IllegalStateException("interrupted while waiting in test", exception);
                }
                return CronExecutionResult.success("report");
            }
        };
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        FakeRedis redis = new FakeRedis();
        CronScheduler replicaA = new CronScheduler(repository, client, message -> { }, new CronLiveHub(8),
                properties, FIXED_CLOCK, redis, "");
        CronScheduler replicaB = new CronScheduler(repository, client, message -> { }, new CronLiveHub(8),
                properties, FIXED_CLOCK, redis, "");
        replicaA.start();
        replicaB.start();
        try {
            replicaA.triggerRunNow(repository.findById("job-active").orElseThrow());
            assertThat(started.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(redis.get("gateway:cron_active_session:job-active")).isEqualTo("cron-active");
            assertThat(replicaB.activeSessionId("job-active")).isEqualTo("cron-active");
            release.countDown();
            waitUntil(() -> redis.get("gateway:cron_active_session:job-active") == null);
            assertThat(replicaB.activeSessionId("job-active")).isNull();
        } finally {
            release.countDown();
            replicaA.stop();
            replicaB.stop();
        }
    }

    private static void insertJob(JdbcCronJobRepository repository, String id, Instant nextRunAt) {
        repository.insert(CronJob.builder()
                .id(id)
                .groupId("group-a")
                .botId("bot-a")
                .userId("user-a")
                .name("hold-job")
                .description("report")
                .cronExpr("0 9 * * *")
                .timezone("UTC")
                .enabled(true)
                .expired(false)
                .deleteAfterRun(false)
                .mode("agent")
                .targets("web")
                .nextRunAt(nextRunAt)
                .createdAt(NOW)
                .updatedAt(NOW)
                .build());
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static final class AwaitingClient implements CronExecutionClient {
        @Override
        public CronExecutionSession openSession(CronExecutionRequest request) {
            return new CronExecutionSession("cron-await", false, false);
        }

        @Override
        public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
            return new CronExecutionResult(null, false, true);
        }
    }

    private static final class FakeRedis implements CronRedisSupport {
        private final Map<String, String> values = new ConcurrentHashMap<>();

        @Override
        public String get(String key) {
            return values.get(key);
        }

        @Override
        public void setex(String key, long ttlSeconds, String value) {
            values.put(key, value);
        }

        @Override
        public void delete(String... keys) {
            for (String key : keys) {
                values.remove(key);
            }
        }

        @Override
        public void publish(String channel, String message) {
            // No subscribers in this fake.
        }

        @Override
        public void pushReplay(String key, String value, int capacity, long ttlSeconds) {
            // Not exercised by permission hold tests.
        }

        @Override
        public List<String> range(String key) {
            return List.of();
        }

        @Override
        public void subscribePattern(String pattern, BiConsumer<String, String> listener) {
            // Not exercised by permission hold tests.
        }

        @Override
        public void close() {
            values.clear();
        }
    }
}
