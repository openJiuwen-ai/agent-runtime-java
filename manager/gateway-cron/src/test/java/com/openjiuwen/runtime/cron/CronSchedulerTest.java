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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Tests for {@link CronScheduler} multi-replica claim and lifecycle.
 *
 * @since 0.1.5
 */
class CronSchedulerTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void tickOnce_twoReplicasSameWake_onlyWinnerRunsAndPushes() throws InterruptedException {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        insertJob(repository, "job-race", NOW, false);
        CountDownLatch pushed = new CountDownLatch(1);
        List<CronPushMessage> messages = new CopyOnWriteArrayList<>();
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);

        CronScheduler replicaA = new CronScheduler(repository, new LocalCronExecutionClient(),
                message -> {
                    messages.add(message);
                    pushed.countDown();
                }, new CronLiveHub(16), properties, FIXED_CLOCK);
        CronScheduler replicaB = new CronScheduler(repository, new LocalCronExecutionClient(),
                message -> {
                    messages.add(message);
                    pushed.countDown();
                }, new CronLiveHub(16), properties, FIXED_CLOCK);
        replicaA.start();
        replicaB.start();
        try {
            replicaA.tickOnce();
            replicaB.tickOnce();
            assertThat(pushed.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(messages).hasSize(1);
            assertThat(messages.get(0).jobId()).isEqualTo("job-race");
            assertThat(messages.get(0).finalText()).isEqualTo("report");

            CronJob stored = repository.findById("job-race").orElseThrow();
            assertThat(stored.getNextRunAt()).isEqualTo(Instant.parse("2026-01-01T09:00:00Z"));
            assertThat(stored.dataString(CronJob.DATA_LAST_SESSION_ID)).startsWith("cron-job-race-");

            int totalRuns = countRuns(replicaA) + countRuns(replicaB);
            assertThat(totalRuns).isEqualTo(1);
        } finally {
            replicaA.stop();
            replicaB.stop();
        }
    }

    @Test
    void tickOnce_staleWakeWithinStartupGrace_isSkipped() {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        insertJob(repository, "job-stale", NOW.minusSeconds(10), false);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(60L);
        CronScheduler scheduler = new CronScheduler(repository, new LocalCronExecutionClient(),
                message -> { }, new CronLiveHub(16), properties, FIXED_CLOCK);
        scheduler.start();
        try {
            assertThat(scheduler.tickOnce()).isZero();
            assertThat(repository.findById("job-stale").orElseThrow().getNextRunAt())
                    .isEqualTo(NOW.minusSeconds(10));
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void tickOnce_oneshotJob_marksExpiredAndDisabled() throws InterruptedException {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        insertJob(repository, "job-once", NOW, true);
        CountDownLatch pushed = new CountDownLatch(1);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        CronScheduler scheduler = new CronScheduler(repository, new LocalCronExecutionClient(),
                message -> pushed.countDown(), new CronLiveHub(16), properties, FIXED_CLOCK);
        scheduler.start();
        try {
            assertThat(scheduler.tickOnce()).isEqualTo(1);
            assertThat(pushed.await(3, TimeUnit.SECONDS)).isTrue();
            CronJob stored = repository.findById("job-once").orElseThrow();
            assertThat(stored.isExpired()).isTrue();
            assertThat(stored.isEnabled()).isFalse();
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void triggerRunNow_bypassesDbClaimAndKeepsNextRunAt() throws InterruptedException {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        Instant future = NOW.plusSeconds(3600);
        insertJob(repository, "job-manual", future, false);
        CountDownLatch pushed = new CountDownLatch(1);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        CronScheduler scheduler = new CronScheduler(repository, new LocalCronExecutionClient(),
                message -> pushed.countDown(), new CronLiveHub(16), properties, FIXED_CLOCK);
        scheduler.start();
        try {
            CronJob job = repository.findById("job-manual").orElseThrow();
            CronScheduler.RunNowResult result = scheduler.triggerRunNow(job);
            assertThat(result.runId()).isEqualTo("job-manual:" + NOW.getEpochSecond());
            assertThat(result.sessionId()).startsWith("cron-job-manual-");
            assertThat(pushed.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(repository.findById("job-manual").orElseThrow().getNextRunAt()).isEqualTo(future);
        } finally {
            scheduler.stop();
        }
    }

    private static void insertJob(JdbcCronJobRepository repository, String id, Instant nextRunAt,
            boolean isDeleteAfterRun) {
        repository.insert(CronJob.builder()
                .id(id)
                .groupId("group-a")
                .botId("bot-a")
                .userId("user-a")
                .name("race-job")
                .description("report")
                .cronExpr("0 9 * * *")
                .timezone("UTC")
                .enabled(true)
                .expired(false)
                .deleteAfterRun(isDeleteAfterRun)
                .mode("agent")
                .targets("web")
                .nextRunAt(nextRunAt)
                .createdAt(NOW)
                .updatedAt(NOW)
                .build());
    }

    private static int countRuns(CronScheduler scheduler) {
        int count = 0;
        for (String suffix : List.of(":0", ":" + NOW.getEpochSecond())) {
            if (scheduler.findRun("job-race" + suffix).isPresent()) {
                count++;
            }
        }
        return count;
    }
}
