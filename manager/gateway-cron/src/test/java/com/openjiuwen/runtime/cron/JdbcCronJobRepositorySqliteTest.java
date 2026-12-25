/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the repositories against the exact SQLite schema written by the
 * Python enterprise Gateway.
 *
 * @since 0.1.6
 */
class JdbcCronJobRepositorySqliteTest {
    private static final String PYTHON_CRON_JOB_DDL = """
            CREATE TABLE cron_job (
                "id" INTEGER NOT NULL,
                "job_id" VARCHAR(64) NOT NULL,
                "group_id" VARCHAR(256),
                "bot_id" VARCHAR(256),
                "user_id" VARCHAR(256),
                "name" VARCHAR(256) NOT NULL,
                "description" VARCHAR(4096),
                "cron_expr" VARCHAR(128) NOT NULL,
                "timezone" VARCHAR(64) NOT NULL,
                "wake_offset_seconds" INTEGER NOT NULL,
                "enabled" BOOLEAN NOT NULL,
                "expired" BOOLEAN NOT NULL,
                "delete_after_run" BOOLEAN NOT NULL,
                "mode" VARCHAR(32) NOT NULL,
                "targets" VARCHAR(256) NOT NULL,
                "session_id" VARCHAR(512),
                "chat_type" VARCHAR(32),
                "next_run_at" DATETIME,
                "created_at" DATETIME NOT NULL,
                "updated_at" DATETIME NOT NULL,
                "data" JSON,
                "reserve1" VARCHAR(256),
                "reserve2" INTEGER,
                "reserve3" INTEGER,
                "reserve4" TEXT,
                "reserve5" JSON,
                PRIMARY KEY ("id")
            )
            """;
    private static final String PYTHON_CRON_POLICY_DDL = """
            CREATE TABLE cron_policy (
                "id" INTEGER NOT NULL,
                "max_jobs_per_user" INTEGER NOT NULL,
                "created_at" DATETIME NOT NULL,
                "updated_at" DATETIME NOT NULL,
                "reserve1" VARCHAR(256),
                "reserve2" INTEGER,
                "reserve3" INTEGER,
                "reserve4" TEXT,
                "reserve5" JSON,
                PRIMARY KEY ("id")
            )
            """;

    @Test
    void findById_readsPythonDoubleEncodedDataAndTextTimestamp(@TempDir Path tempDir) throws SQLException {
        SQLiteDataSource dataSource = newDataSource(tempDir);
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO cron_job (job_id, group_id, bot_id, user_id, name, description, "
                                + "cron_expr, timezone, wake_offset_seconds, enabled, expired, "
                                + "delete_after_run, mode, targets, next_run_at, created_at, updated_at, data) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, "py-job");
            statement.setString(2, "group-a");
            statement.setString(3, "bot-a");
            statement.setString(4, "user-a");
            statement.setString(5, "python job");
            statement.setString(6, "report");
            statement.setString(7, "0 8 * * *");
            statement.setString(8, "Asia/Shanghai");
            statement.setInt(9, 0);
            statement.setInt(10, 1);
            statement.setInt(11, 0);
            statement.setInt(12, 0);
            statement.setString(13, "agent");
            statement.setString(14, "web");
            statement.setString(15, "2026-12-23 00:00:00.000000");
            statement.setString(16, "2026-12-22 02:18:18.736905");
            statement.setString(17, "2026-12-22 02:18:18.738704");
            statement.setString(18, "\"{\\\"project_id\\\": \\\"default\\\", \\\"work_mode\\\": \\\"work\\\"}\"");
            statement.executeUpdate();
        }

        JdbcCronJobRepository repository = new JdbcCronJobRepository(dataSource);
        CronJob job = repository.findById("py-job").orElseThrow();

        assertThat(job.getGroupId()).isEqualTo("group-a");
        assertThat(job.getNextRunAt()).isEqualTo(Instant.parse("2026-12-23T00:00:00Z"));
        assertThat(job.getCreatedAt()).isEqualTo(Instant.parse("2026-12-22T02:18:18.736905Z"));
        assertThat(job.getData()).containsEntry(CronJob.DATA_PROJECT_ID, "default")
                .containsEntry(CronJob.DATA_WORK_MODE, "work");
        assertThat(repository.listActive()).hasSize(1);
    }

    @Test
    void insertAndClaim_writeSqliteTextCompatibleWithPython(@TempDir Path tempDir) throws SQLException {
        SQLiteDataSource dataSource = newDataSource(tempDir);
        JdbcCronJobRepository repository = new JdbcCronJobRepository(dataSource);
        Instant fireAt = Instant.parse("2026-01-01T01:00:00Z");
        Instant next = Instant.parse("2026-01-02T01:00:00Z");
        CronJob job = CronJob.builder()
                .id("java-job")
                .groupId("group-a")
                .botId("bot-a")
                .userId("user-a")
                .name("java job")
                .description("report")
                .cronExpr("0 9 * * *")
                .timezone("Asia/Shanghai")
                .enabled(true)
                .targets("web")
                .nextRunAt(fireAt)
                .createdAt(fireAt)
                .updatedAt(fireAt)
                .putData(CronJob.DATA_PROJECT_ID, "default")
                .build();

        assertThat(repository.insert(job)).isTrue();
        assertThat(repository.insert(job)).isFalse();
        assertThat(repository.claimPeriodic("java-job", fireAt, next, fireAt.plusSeconds(1))).isTrue();
        assertThat(repository.claimPeriodic("java-job", fireAt, next, fireAt.plusSeconds(1))).isFalse();

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT next_run_at, created_at, data FROM cron_job WHERE job_id = ?")) {
            statement.setString(1, "java-job");
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("next_run_at")).isEqualTo("2026-01-02 01:00:00.000000");
                assertThat(rs.getString("created_at")).isEqualTo("2026-01-01 01:00:00.000000");
                assertThat(rs.getString("data")).contains("\"project_id\"").contains("\"default\"");
            }
        }
        assertThat(repository.findById("java-job").orElseThrow().getNextRunAt()).isEqualTo(next);
    }

    @Test
    void policyRepository_roundTripsOnSqlite(@TempDir Path tempDir) throws SQLException {
        SQLiteDataSource dataSource = newDataSource(tempDir);
        JdbcCronPolicyRepository repository = new JdbcCronPolicyRepository(dataSource);

        CronPolicy inserted = repository.insert(10);
        assertThat(inserted.maxJobsPerUser()).isEqualTo(10);
        assertThat(repository.find().orElseThrow().createdAt()).isNotNull();
        assertThat(repository.update(inserted.id(), 20).maxJobsPerUser()).isEqualTo(20);
        repository.delete();
        assertThat(repository.find()).isEmpty();
    }

    private static SQLiteDataSource newDataSource(Path tempDir) throws SQLException {
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("gateway.db").toAbsolutePath());
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(PYTHON_CRON_JOB_DDL);
            statement.execute("CREATE UNIQUE INDEX ix_cron_job_job_id ON cron_job (\"job_id\")");
            statement.execute(PYTHON_CRON_POLICY_DDL);
        }
        return dataSource;
    }
}
