/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config.store;

import com.openjiuwen.service.adapters.agentcore.enterprise.config.TemplateSlot;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Uses a real SQLite file with Python-style JSON text, integer booleans and datetime strings. */
class SqliteGatewayStoreTest {

    @TempDir
    Path directory;

    @Test
    void readsGatewayRowsAndWritesQuotaUsageIntoTheSharedFile() throws Exception {
        Path database = directory.resolve("gateway.db");
        Map<String, String> environment = Map.of(GatewayDbSettings.TYPE_ENVIRONMENT, "sqlite",
                GatewayDbSettings.SQLITE_PATH_ENVIRONMENT, database.toString());
        GatewayDbSettings settings = GatewayDbSettings.fromEnvironment(environment::get);
        try (Connection connection = DriverManager.getConnection(settings.jdbcUrl());
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE agent_template (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "template_id VARCHAR(100), template_name VARCHAR(128), template_ref TEXT, "
                    + "enabled BOOLEAN, data TEXT, created_at DATETIME, updated_at DATETIME)");
            statement.execute("CREATE TABLE model_template (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "template_id VARCHAR(100), model_id VARCHAR(128), model_type TEXT, parameters TEXT, "
                    + "enabled BOOLEAN, verify_ssl BOOLEAN, data TEXT, created_at DATETIME, updated_at DATETIME)");
            statement.execute("CREATE TABLE workspace_quota_usage (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "user_id VARCHAR(64) NOT NULL, group_id VARCHAR(64) NOT NULL, bot_id VARCHAR(64) NOT NULL, "
                    + "agent_id VARCHAR(64) NOT NULL DEFAULT '', used_bytes BIGINT NOT NULL, "
                    + "reported_at DATETIME NOT NULL, created_at DATETIME NOT NULL, updated_at DATETIME NOT NULL, "
                    + "UNIQUE(user_id, group_id, bot_id))");
            statement.execute("INSERT INTO agent_template(template_id, template_ref, enabled, created_at, updated_at) "
                    + "VALUES('agent-1', '{\"default_model\":[\"model-1\"]}', 1, "
                    + "'2026-12-23 10:00:00', '2026-12-23 10:00:00')");
            statement.execute("INSERT INTO model_template(template_id, model_id, model_type, parameters, enabled, "
                    + "verify_ssl, created_at, updated_at) VALUES('model-1', 'mock-model', '[\"default\"]', "
                    + "'{\"temperature\":0.5}', 1, 0, '2026-12-23 10:00:00', '2026-12-23 10:00:00')");
        }

        try (JdbcGatewayStore store = JdbcGatewayStore.sqlite(new GatewayConnectionPool(settings))) {
            assertThat(store.findAgentTemplate("agent-1")).isPresent().hasValueSatisfying(row -> {
                assertThat(row.get("enabled")).isEqualTo(Boolean.TRUE);
                assertThat(row.get("template_ref")).isEqualTo(Map.of("default_model", List.of("model-1")));
            });
            assertThat(store.findEnabledTemplates(TemplateSlot.DEFAULT_MODEL, List.of("model-1")))
                    .singleElement().satisfies(row -> {
                        assertThat(row.get("verify_ssl")).isEqualTo(Boolean.FALSE);
                        assertThat(row.get("model_type")).isEqualTo(List.of("default"));
                        assertThat(row.get("parameters")).isEqualTo(Map.of("temperature", 0.5));
                    });
            store.insertWorkspaceQuotaUsage("user-1", "group-1", "bot-1", 42,
                    LocalDateTime.of(2026, 12, 23, 11, 0));
            store.updateWorkspaceQuotaUsage("user-1", "group-1", "bot-1", 84,
                    LocalDateTime.of(2026, 12, 23, 11, 1));
            assertThat(store.findWorkspaceQuotaUsage("user-1", "group-1", "bot-1")).isPresent()
                    .hasValueSatisfying(row -> assertThat(((Number) row.get("used_bytes")).longValue()).isEqualTo(84));
        }

        try (Connection connection = DriverManager.getConnection(settings.jdbcUrl());
                Statement statement = connection.createStatement()) {
            try (ResultSet result = statement.executeQuery("SELECT used_bytes, reported_at FROM "
                    + "workspace_quota_usage WHERE user_id='user-1'")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getLong("used_bytes")).isEqualTo(84);
                assertThat(result.getString("reported_at")).isEqualTo("2026-12-23 11:01:00");
            }
            try (ResultSet result = statement.executeQuery("PRAGMA journal_mode")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualToIgnoringCase("wal");
            }
        }
    }
}
