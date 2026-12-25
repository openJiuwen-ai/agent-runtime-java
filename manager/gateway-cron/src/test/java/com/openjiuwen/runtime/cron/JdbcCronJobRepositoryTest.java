/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link JdbcCronJobRepository}.
 *
 * @since 0.1.5
 */
class JdbcCronJobRepositoryTest {

    @Test
    void insert_findListUpdateDelete_roundTripsPythonSchema() {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        CronJob job = CronJob.builder()
                .id("job-1")
                .groupId("group-a")
                .botId("bot-a")
                .userId("user-a")
                .name("daily")
                .description("report")
                .cronExpr("0 9 * * *")
                .timezone("Asia/Shanghai")
                .wakeOffsetSeconds(30)
                .enabled(true)
                .expired(false)
                .deleteAfterRun(false)
                .mode("agent")
                .targets("web")
                .nextRunAt(now.plusSeconds(3600))
                .createdAt(now)
                .updatedAt(now)
                .putData(CronJob.DATA_PROJECT_ID, "project-1")
                .putData(CronJob.DATA_WORK_MODE, "work")
                .putData(CronJob.DATA_TIMEOUT_SECONDS, 900)
                .build();

        assertThat(repository.insert(job)).isTrue();
        assertThat(repository.insert(job)).isFalse();

        CronJob loaded = repository.findById("job-1").orElseThrow();
        assertThat(loaded.getName()).isEqualTo("daily");
        assertThat(loaded.getWakeOffsetSeconds()).isEqualTo(30);
        assertThat(loaded.getNextRunAt()).isEqualTo(now.plusSeconds(3600));
        assertThat(loaded.projectId()).isEqualTo("project-1");
        assertThat(loaded.dataInteger(CronJob.DATA_TIMEOUT_SECONDS)).isEqualTo(900);
        assertThat(repository.listByTenant(CronTestSupport.tenant())).hasSize(1);
        assertThat(repository.listActive()).hasSize(1);
        assertThat(repository.countActiveByTenant(CronTestSupport.tenant())).isEqualTo(1);

        CronJob updated = loaded.toBuilder().name("renamed").enabled(false).updatedAt(now.plusSeconds(5)).build();
        assertThat(repository.update(updated)).isTrue();
        assertThat(repository.findById("job-1").orElseThrow().getName()).isEqualTo("renamed");
        assertThat(repository.listActive()).isEmpty();

        assertThat(repository.delete("job-1")).isTrue();
        assertThat(repository.findById("job-1")).isEmpty();
    }

    @Test
    void claimPeriodic_secondReplicaLoses_afterNextRunAdvanced() {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        Instant fireAt = Instant.parse("2026-01-01T01:00:00Z");
        Instant next = Instant.parse("2026-01-02T01:00:00Z");
        Instant now = fireAt.plusSeconds(1);
        repository.insert(CronJob.builder()
                .id("job-claim")
                .groupId("group-a")
                .botId("bot-a")
                .userId("user-a")
                .name("daily")
                .description("report")
                .cronExpr("0 9 * * *")
                .timezone("Asia/Shanghai")
                .enabled(true)
                .targets("web")
                .nextRunAt(fireAt)
                .createdAt(now)
                .updatedAt(now)
                .build());

        assertThat(repository.claimPeriodic("job-claim", fireAt, next, now)).isTrue();
        assertThat(repository.claimPeriodic("job-claim", fireAt, next, now)).isFalse();
        assertThat(repository.findById("job-claim").orElseThrow().getNextRunAt()).isEqualTo(next);
    }

    @Test
    void claimOneshot_marksExpiredAndDisabled() {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        Instant fireAt = Instant.parse("2026-01-01T01:00:00Z");
        repository.insert(CronJob.builder()
                .id("job-once")
                .groupId("group-a")
                .botId("bot-a")
                .userId("user-a")
                .name("once")
                .description("report")
                .cronExpr("0 9 * * *")
                .timezone("Asia/Shanghai")
                .enabled(true)
                .deleteAfterRun(true)
                .targets("web")
                .nextRunAt(fireAt)
                .createdAt(fireAt)
                .updatedAt(fireAt)
                .build());

        assertThat(repository.claimOneshot("job-once", fireAt, fireAt)).isTrue();
        assertThat(repository.claimOneshot("job-once", fireAt, fireAt)).isFalse();
        CronJob loaded = repository.findById("job-once").orElseThrow();
        assertThat(loaded.isExpired()).isTrue();
        assertThat(loaded.isEnabled()).isFalse();
    }

    @Test
    void updateLastSessionId_preservesDataAndUpdatesTimestamp() {
        JdbcCronJobRepository repository = new JdbcCronJobRepository(CronTestSupport.newDataSource());
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        repository.insert(CronJob.builder()
                .id("job-session")
                .groupId("group-a")
                .botId("bot-a")
                .userId("user-a")
                .name("daily")
                .description("report")
                .cronExpr("0 9 * * *")
                .timezone("Asia/Shanghai")
                .enabled(true)
                .targets("web")
                .createdAt(now)
                .updatedAt(now)
                .putData(CronJob.DATA_PROJECT_ID, "project-1")
                .build());

        assertThat(repository.updateLastSessionId("job-session", "cron-session-1", now.plusSeconds(10))).isTrue();
        CronJob loaded = repository.findById("job-session").orElseThrow();
        assertThat(loaded.dataString(CronJob.DATA_LAST_SESSION_ID)).isEqualTo("cron-session-1");
        assertThat(loaded.projectId()).isEqualTo("project-1");
        assertThat(loaded.getUpdatedAt()).isEqualTo(now.plusSeconds(10));
    }

    @Test
    void policyRepository_upsertCoerceDelete() {
        JdbcCronPolicyRepository repository = new JdbcCronPolicyRepository(CronTestSupport.newDataSource());
        assertThat(repository.find()).isEmpty();
        CronPolicy inserted = repository.insert(10);
        assertThat(inserted.maxJobsPerUser()).isEqualTo(10);
        CronPolicy updated = repository.update(inserted.id(), 0);
        assertThat(updated.maxJobsPerUser()).isZero();
        assertThat(repository.find()).map(CronPolicy::maxJobsPerUser).contains(0);
        repository.delete();
        assertThat(repository.find()).isEmpty();
    }
}
