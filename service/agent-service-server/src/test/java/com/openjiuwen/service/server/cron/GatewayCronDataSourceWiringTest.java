/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.runtime.cron.CronJobRepository;
import com.openjiuwen.runtime.cron.CronPolicyRepository;
import com.openjiuwen.runtime.cron.GatewayCronAutoConfiguration;
import com.openjiuwen.runtime.cron.JdbcCronJobRepository;
import com.openjiuwen.runtime.cron.JdbcCronPolicyRepository;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.GatewayDataSourceAutoConfiguration;

import com.zaxxer.hikari.HikariDataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Statement;

import javax.sql.DataSource;

/**
 * Verifies that the shared HikariCP gateway data source activates the JDBC cron repositories in place of the
 * personal-edition file store.
 */
class GatewayCronDataSourceWiringTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(GatewayDataSourceAutoConfiguration.class,
                    GatewayCronAutoConfiguration.class))
            .withPropertyValues("openjiuwen.agent-server.edition=enterprise");

    @Test
    void enterpriseGatewayDb_bindsCronReposToHikariDataSource(@TempDir Path directory)
            throws Exception {
        Path database = directory.resolve("gateway.db");
        String sqlitePath = database.toAbsolutePath().toString().replace('\\', '/');
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + sqlitePath);
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE cron_job (job_id TEXT PRIMARY KEY, group_id TEXT, bot_id TEXT, "
                    + "user_id TEXT, name TEXT, description TEXT, cron_expr TEXT, timezone TEXT, "
                    + "wake_offset_seconds INTEGER, enabled INTEGER, expired INTEGER, delete_after_run INTEGER, "
                    + "mode TEXT, targets TEXT, session_id TEXT, chat_type TEXT, next_run_at TEXT, "
                    + "created_at TEXT, updated_at TEXT, data TEXT)");
            statement.execute("CREATE TABLE cron_policy (id INTEGER PRIMARY KEY, max_jobs_per_user INTEGER, "
                    + "created_at TEXT, updated_at TEXT)");
        }
        runner.withPropertyValues("GATEWAY_DB_TYPE=sqlite", "GATEWAY_SQLITE_PATH=" + sqlitePath).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(DataSource.class);
            assertThat(context).hasSingleBean(HikariDataSource.class);
            assertThat(context.getBean(CronJobRepository.class)).isInstanceOf(JdbcCronJobRepository.class);
            assertThat(context.getBean(CronPolicyRepository.class)).isInstanceOf(JdbcCronPolicyRepository.class);
        });
    }

    @Test
    void personalEdition_createsNoGatewayDataSource() {
        runner.withPropertyValues("openjiuwen.agent-server.edition=personal",
                "GATEWAY_DB_TYPE=sqlite", "GATEWAY_SQLITE_PATH=/tmp/never-used.db").run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DataSource.class);
                    assertThat(context).doesNotHaveBean(CronJobRepository.class);
                });
    }
}
