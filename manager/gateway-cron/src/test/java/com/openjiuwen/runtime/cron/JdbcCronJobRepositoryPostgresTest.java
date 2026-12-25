/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * PostgreSQL repository integration test against the Python-equivalent
 * {@code cron_job} schema. Requires a PostgreSQL instance and table created by
 * the caller; skipped unless {@code CRON_PG_URL} is set.
 *
 * @since 0.1.5
 */
class JdbcCronJobRepositoryPostgresTest {

    @Test
    void insertAndRead_documentedPostgresSchema_roundTripsDataJson() {
        String url = System.getenv("CRON_PG_URL");
        assumeTrue(url != null && !url.isBlank(), "CRON_PG_URL is not set");
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(url);
        dataSource.setUser(System.getenv().getOrDefault("CRON_PG_USER", "postgres"));
        dataSource.setPassword(System.getenv().getOrDefault("CRON_PG_PASSWORD", "postgres"));
        JdbcCronJobRepository repository = new JdbcCronJobRepository(dataSource);
        String jobId = "pg-" + System.nanoTime();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        CronJob job = CronJob.builder()
                .id(jobId)
                .groupId("group-pg")
                .botId("bot-pg")
                .userId("user-pg")
                .name("pg-job")
                .description("pg report")
                .cronExpr("0 9 * * *")
                .timezone("Asia/Shanghai")
                .enabled(true)
                .targets("web")
                .nextRunAt(now.plusSeconds(3600))
                .createdAt(now)
                .updatedAt(now)
                .putData(CronJob.DATA_PROJECT_ID, "project-pg")
                .putData(CronJob.DATA_WORK_MODE, "work")
                .build();
        try {
            assertThat(repository.insert(job)).isTrue();
            CronJob loaded = repository.findById(jobId).orElseThrow();
            assertThat(loaded.projectId()).isEqualTo("project-pg");
            assertThat(loaded.getNextRunAt()).isEqualTo(now.plusSeconds(3600));
        } finally {
            repository.delete(jobId);
        }
    }
}
