/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.h2.jdbcx.JdbcDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/**
 * Creates an H2 database with the exact Python {@code cron_job} and
 * {@code cron_policy} columns for repository and scheduler tests.
 *
 * @since 0.1.5
 */
final class CronTestSupport {
    private CronTestSupport() {
    }

    static JdbcDataSource newDataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:cron_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE cron_job ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + "job_id VARCHAR(64) NOT NULL,"
                    + "group_id VARCHAR(256),"
                    + "bot_id VARCHAR(256),"
                    + "user_id VARCHAR(256),"
                    + "name VARCHAR(256) NOT NULL,"
                    + "description VARCHAR(4096),"
                    + "cron_expr VARCHAR(128) NOT NULL,"
                    + "timezone VARCHAR(64) NOT NULL,"
                    + "wake_offset_seconds INT NOT NULL DEFAULT 0,"
                    + "enabled BOOLEAN NOT NULL DEFAULT TRUE,"
                    + "expired BOOLEAN NOT NULL DEFAULT FALSE,"
                    + "delete_after_run BOOLEAN NOT NULL DEFAULT FALSE,"
                    + "mode VARCHAR(32) NOT NULL DEFAULT 'agent',"
                    + "targets VARCHAR(256) NOT NULL,"
                    + "session_id VARCHAR(512),"
                    + "chat_type VARCHAR(32),"
                    + "next_run_at TIMESTAMP,"
                    + "created_at TIMESTAMP NOT NULL,"
                    + "updated_at TIMESTAMP NOT NULL,"
                    + "data CLOB,"
                    + "reserve1 VARCHAR(256),"
                    + "reserve2 VARCHAR(256),"
                    + "reserve3 VARCHAR(256),"
                    + "reserve4 VARCHAR(256),"
                    + "reserve5 VARCHAR(256))");
            statement.execute("CREATE UNIQUE INDEX ix_cron_job_job_id ON cron_job(job_id)");
            statement.execute("CREATE TABLE cron_policy ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + "max_jobs_per_user INT NOT NULL DEFAULT 5,"
                    + "created_at TIMESTAMP NOT NULL,"
                    + "updated_at TIMESTAMP NOT NULL,"
                    + "reserve1 VARCHAR(256),"
                    + "reserve2 VARCHAR(256),"
                    + "reserve3 VARCHAR(256),"
                    + "reserve4 VARCHAR(256),"
                    + "reserve5 VARCHAR(256))");
        } catch (SQLException exception) {
            throw new IllegalStateException("failed to create cron test schema", exception);
        }
        return dataSource;
    }

    static CronJobCreateRequest createRequest(String name, String cronExpr) {
        return new CronJobCreateRequest(null, name, cronExpr, "Asia/Shanghai", "daily report body",
                true, "web", null, null, null, "agent", 0, false, 600, null, null, null, null, null, "work",
                null, null, null);
    }

    static CronTenantIdentity tenant() {
        return new CronTenantIdentity("group-a", "bot-a", "user-a");
    }
}
